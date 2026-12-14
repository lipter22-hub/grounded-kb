package com.zhiyuan.kb.cache;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.matchesPattern;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.chat.ChatCitation;
import com.zhiyuan.kb.chat.LlmClient;
import com.zhiyuan.kb.common.ratelimit.RateLimiter;
import com.zhiyuan.kb.common.ratelimit.RedisSlidingWindowRateLimiter;
import com.zhiyuan.kb.document.entity.DocumentEntity;
import com.zhiyuan.kb.document.mapper.DocumentMapper;
import com.zhiyuan.kb.embedding.EmbeddingClient;
import com.zhiyuan.kb.rerank.RerankClient;
import com.zhiyuan.kb.storage.FileStorage;
import com.zhiyuan.kb.storage.LocalFileStorage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 「类 Docker 生产配置」整栈集成测试：开启 Redis 问答缓存、Redis 分布式限流、本地文件存储与 TraceId 过滤器，
 * 其余外部依赖（LLM/Rerank/Embedding）用桩替换；真实 PostgreSQL(pgvector) + Flyway + 真实 Redis 容器。
 *
 * <p>docker-compose 中正是 {@code REDIS_ENABLED=true}、{@code RATE_LIMIT_REDIS_ENABLED=true}、
 * {@code STORAGE_TYPE=local}、{@code OSS_ENABLED=false}，而单元测试/其他集成测试都在默认的
 * 「无 Redis + 内存限流 + 内存存储」路径上；本测试验证这些条件同时打开时 Spring 装配无歧义、
 * 缓存命中/版本失效走真实 Redis、限流窗口走 Redis Lua，且 429 响应同样携带 {@code X-Trace-Id}。</p>
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "app.redis.enabled=true",
        "app.rate-limit.redis-enabled=true",
        "app.rate-limit.chat-limit=2",
        "app.rate-limit.window-seconds=60",
        "app.storage.type=local",
        "app.oss.enabled=false",
        "app.embedding.enabled=false",
        "app.rerank.enabled=true",
        "app.rerank.api-key=test-key",
        "app.rerank.base-url=http://127.0.0.1:1",
        "app.chat.enabled=true",
        "app.chat.api-key=test-key",
        "app.chat.base-url=http://127.0.0.1:1",
        "app.chat.min-score=0.2",
        "app.chat.top-k=5",
        "app.chat.retrieval-candidates=10"})
@AutoConfigureMockMvc
class RedisEnabledStackIntegrationTest {

    private static final int EMBEDDING_DIMENSIONS = 1024;
    private static final String TRACE_HEADER = "X-Trace-Id";
    private static final String TRACE_PATTERN = "[0-9a-f]{32}";
    private static final String CACHE_VERSION_KEY = "kb:cache:version";
    private static final String CHAT_LIMIT_KEY = "kb:ratelimit:chat:127.0.0.1";

    private static final Path STORAGE_DIR = createStorageDir();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("pgvector/pgvector:pg17");

    @Container
    static final GenericContainer<?> REDIS = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("spring.data.redis.host", REDIS::getHost);
        registry.add("spring.data.redis.port", () -> REDIS.getMappedPort(6379));
        registry.add("app.storage.local-path", () -> STORAGE_DIR.toString());
    }

    @TestConfiguration
    static class StubEmbeddingConfig {

        @Bean
        @Primary
        EmbeddingClient stubEmbeddingClient() {
            return new FixedEmbeddingClient();
        }
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private AnswerCache answerCache;

    @Autowired
    private RateLimiter rateLimiter;

    @Autowired
    private FileStorage fileStorage;

    @Autowired
    private DocumentMapper documentMapper;

    @Autowired
    private StringRedisTemplate redisTemplate;

    @MockitoBean
    private LlmClient llmClient;

    @MockitoBean
    private RerankClient rerankClient;

    @BeforeEach
    void resetState() {
        reset(llmClient, rerankClient);
        redisTemplate.execute((RedisCallback<Object>) connection -> {
            connection.serverCommands().flushDb();
            return null;
        });
        jdbcTemplate.update("DELETE FROM chat_message");
        jdbcTemplate.update("DELETE FROM conversation");
        jdbcTemplate.update("DELETE FROM document_chunk");
        jdbcTemplate.update("DELETE FROM document");
    }

    @Test
    void enabledConditions_wireRedisCacheRedisRateLimiterAndLocalStorage() {
        assertThat(answerCache).isInstanceOf(QaCacheService.class);
        assertThat(rateLimiter).isInstanceOf(RedisSlidingWindowRateLimiter.class);
        assertThat(fileStorage).isInstanceOf(LocalFileStorage.class);
    }

    @Test
    void chatCacheHit_usesRealRedisAndRateLimitRejectsThirdCallWithTraceId() throws Exception {
        String question = "缓存问题";
        String answerText = "Redis 缓存答案 [1]";
        ChatCitation citation = new ChatCitation(1, 100L, 1L, "doc.md", 0, "标题", "缓存引用内容");
        answerCache.put(question, "", 5, new CachedAnswer(false, answerText, List.of(citation)));

        // 答案确实写入真实 Redis：版本化键 + 约 3600s TTL
        assertThat(redisVersion()).isEqualTo("0");
        String redisKey = QaCacheService.answerKey("0", question, "", 5);
        assertThat(redisTemplate.hasKey(redisKey)).isTrue();
        assertThat(redisTemplate.getExpire(redisKey, TimeUnit.SECONDS)).isBetween(3500L, 3600L);

        String body = "{\"question\":\"" + question + "\"}";
        MvcResult first = mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andExpect(header().string(TRACE_HEADER, matchesPattern(TRACE_PATTERN)))
                .andReturn();
        JsonNode data = objectMapper.readTree(first.getResponse().getContentAsByteArray()).path("data");
        assertThat(data.path("cached").asBoolean()).isTrue();
        assertThat(data.path("refused").asBoolean()).isFalse();
        assertThat(data.path("answer").asText()).isEqualTo(answerText);
        assertThat(data.path("citations").size()).isEqualTo(1);
        assertThat(data.path("citations").get(0).path("documentName").asText()).isEqualTo("doc.md");
        assertThat(data.path("citations").get(0).path("content").asText()).isEqualTo("缓存引用内容");
        // 命中缓存：不检索、不调大模型
        verifyNoInteractions(llmClient, rerankClient);

        // 第 2 次仍放行（chat-limit=2），Redis 窗口计数应为 2
        mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.cached").value(true));
        assertThat(redisTemplate.opsForZSet().zCard(CHAT_LIMIT_KEY)).isEqualTo(2L);
        assertThat(redisTemplate.getExpire(CHAT_LIMIT_KEY, TimeUnit.SECONDS)).isBetween(1L, 60L);

        // 第 3 次被 Redis 限流器拒绝：429 + Retry-After，且仍带 X-Trace-Id（TraceIdFilter 先于限流过滤器）
        MvcResult third = mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists("Retry-After"))
                .andExpect(header().string(TRACE_HEADER, matchesPattern(TRACE_PATTERN)))
                .andReturn();
        long retryAfter = Long.parseLong(third.getResponse().getHeader("Retry-After"));
        assertThat(retryAfter).isBetween(1L, 60L);
        JsonNode rejected = objectMapper.readTree(third.getResponse().getContentAsByteArray());
        assertThat(rejected.path("code").asInt()).isEqualTo(429);
        assertThat(rejected.path("message").asText()).contains("请求过于频繁");
        // 被拒绝的请求不会再写入窗口成员
        assertThat(redisTemplate.opsForZSet().zCard(CHAT_LIMIT_KEY)).isEqualTo(2L);
    }

    @Test
    void deleteDocument_bumpsRedisCacheVersionAndRemovesLocalFile() throws Exception {
        String question = "会被删除失效的问题";
        answerCache.put(question, "", 5, new CachedAnswer(false, "旧答案", List.of()));
        assertThat(answerCache.get(question, "", 5)).isNotNull();
        assertThat(redisVersion()).isEqualTo("0");

        // 造一个已落盘、已切块的文档
        DocumentEntity document = new DocumentEntity();
        document.setOriginalName("to-delete.md");
        document.setStorageKey("documents/to-delete.md");
        document.setContentType("text/markdown");
        document.setSizeBytes(10L);
        document.setStatus("EMBEDDED");
        documentMapper.insert(document);
        long documentId = document.getId();
        jdbcTemplate.update("INSERT INTO document_chunk (document_id, chunk_index, content, token_count) "
                + "VALUES (?, 0, ?, 2)", documentId, "删除前切块");
        Path storedFile = STORAGE_DIR.resolve("documents/to-delete.md");
        Files.createDirectories(storedFile.getParent());
        Files.writeString(storedFile, "content");

        mockMvc.perform(delete("/api/documents/{id}", documentId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(header().string(TRACE_HEADER, matchesPattern(TRACE_PATTERN)));

        // DB：文档与切块都被删除
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM document WHERE id = ?", Long.class, documentId))
                .isZero();
        assertThat(jdbcTemplate.queryForObject(
                "SELECT count(*) FROM document_chunk WHERE document_id = ?", Long.class, documentId)).isZero();
        // 本地文件被删除
        assertThat(Files.exists(storedFile)).isFalse();
        // Redis：缓存版本递增，旧答案失效
        assertThat(redisVersion()).isEqualTo("1");
        assertThat(answerCache.get(question, "", 5)).isNull();
        // 再次删除返回 404
        mockMvc.perform(delete("/api/documents/{id}", documentId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    @Test
    void upload_writesToConfiguredLocalDir_andDeleteRemovesIt() throws Exception {
        String content = "# 本地存储\n\n本地上传的正文段落，用于验证本地文件存储与删除。";
        MockMultipartFile file = new MockMultipartFile(
                "file", "local-upload.md", "text/markdown", content.getBytes(StandardCharsets.UTF_8));

        MvcResult upload = mockMvc.perform(multipart("/api/documents").file(file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.status").value("UPLOADED"))
                .andExpect(header().string(TRACE_HEADER, matchesPattern(TRACE_PATTERN)))
                .andReturn();
        long documentId = objectMapper.readTree(upload.getResponse().getContentAsByteArray())
                .path("data").path("id").asLong();
        assertThat(documentId).isPositive();

        String storageKey = jdbcTemplate.queryForObject(
                "SELECT storage_key FROM document WHERE id = ?", String.class, documentId);
        // 本地存储 key 形如 yyyy/MM/dd/<uuid>.md，落在 app.storage.local-path 下
        assertThat(storageKey).matches("\\d{4}/\\d{2}/\\d{2}/[0-9a-f-]{36}\\.md");
        Path storedFile = STORAGE_DIR.resolve(storageKey);
        assertThat(Files.exists(storedFile)).isTrue();
        assertThat(Files.readString(storedFile, StandardCharsets.UTF_8)).isEqualTo(content);
        assertThat(fileStorage.open(storageKey)).isNotNull();

        awaitTerminalStatus(documentId);

        mockMvc.perform(delete("/api/documents/{id}", documentId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200));
        assertThat(Files.exists(storedFile)).isFalse();
        assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM document WHERE id = ?", Long.class, documentId))
                .isZero();
    }

    // ---------------------------------------------------------------- helpers

    private String redisVersion() {
        String value = redisTemplate.opsForValue().get(CACHE_VERSION_KEY);
        return value == null || value.isBlank() ? "0" : value.trim();
    }

    private void awaitTerminalStatus(long documentId) throws InterruptedException {
        long deadline = System.nanoTime() + 10_000_000_000L;
        while (System.nanoTime() < deadline) {
            String status = jdbcTemplate.queryForObject(
                    "SELECT status FROM document WHERE id = ?", String.class, documentId);
            if ("EMBEDDED".equals(status) || "FAILED".equals(status)) {
                return;
            }
            Thread.sleep(100);
        }
    }

    private static Path createStorageDir() {
        try {
            return Files.createTempDirectory("kb-local-storage-it-").toAbsolutePath().normalize();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    /** 固定维度桩向量：测试只走缓存命中/上传链路，不做真实检索排序。 */
    static final class FixedEmbeddingClient implements EmbeddingClient {

        @Override
        public int dimensions() {
            return EMBEDDING_DIMENSIONS;
        }

        @Override
        public List<float[]> embedAll(List<String> texts) {
            List<float[]> vectors = new ArrayList<>(texts.size());
            for (int i = 0; i < texts.size(); i++) {
                float[] vector = new float[EMBEDDING_DIMENSIONS];
                vector[0] = 1.0f;
                vectors.add(vector);
            }
            return vectors;
        }
    }
}
