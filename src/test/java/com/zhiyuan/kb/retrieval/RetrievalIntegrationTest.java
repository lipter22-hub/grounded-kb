package com.zhiyuan.kb.retrieval;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.embedding.EmbeddingClient;
import com.zhiyuan.kb.embedding.VectorFormatter;
import com.zhiyuan.kb.storage.FileStorage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 混合召回集成测试：真实 PostgreSQL(pgvector) 容器 + Flyway；
 * 切块直接写入受控向量，验证「向量召回 + BM25 关键词召回 + RRF 融合 + POST /api/search」整条链路。
 *
 * <p>没有 Docker 时整类自动跳过。</p>
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "app.oss.enabled=false",
        "app.embedding.enabled=false",
        "app.rerank.enabled=false",
        "app.chat.enabled=false"})
@AutoConfigureMockMvc
class RetrievalIntegrationTest {

    private static final int EMBEDDING_DIMENSIONS = 1024;

    private static final String EVAL_CONTENT = "评测指标：Recall@5、MRR、引用准确率；用评测集对比不同检索策略。";
    private static final String DEPLOY_CONTENT = "部署需要设置环境变量 DB_URL、DASHSCOPE_API_KEY；服务端口 8080。";
    private static final String VECTOR_ONLY_CONTENT = "这是一段与主题无关的内容，仅用于验证向量召回的顺序。";

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("pgvector/pgvector:pg17");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @TestConfiguration
    static class TestDoublesConfig {

        @Bean
        @Primary
        FileStorage inMemoryFileStorage() {
            return new InMemoryFileStorage();
        }

        @Bean
        @Primary
        EmbeddingClient stubEmbeddingClient() {
            return new StubEmbeddingClient();
        }
    }

    @BeforeEach
    void setUp() {
        jdbcTemplate.update("DELETE FROM document_chunk");
        jdbcTemplate.update("DELETE FROM document");
        long evalDoc = insertDocument("评测体系.md");
        long deployDoc = insertDocument("部署手册.md");
        long miscDoc = insertDocument("杂项.md");
        insertChunk(evalDoc, 0, EVAL_CONTENT, "评测指标定义", oneHot(0));
        insertChunk(deployDoc, 0, DEPLOY_CONTENT, "部署", oneHot(1));
        insertChunk(miscDoc, 0, VECTOR_ONLY_CONTENT, "其它", oneHot(0));
    }

    @Test
    void search_evalQuery_returnsHybridFusedResults() throws Exception {
        JsonNode body = search("评测指标", 5);

        JsonNode results = body.path("data").path("results");
        assertThat(results.isArray()).isTrue();
        assertThat(results.size()).isEqualTo(3);

        JsonNode top = results.get(0);
        assertThat(top.path("documentName").asText()).isEqualTo("评测体系.md");
        assertThat(top.path("vectorRank").asInt()).isEqualTo(1);
        assertThat(top.path("keywordRank").asInt()).isEqualTo(1);
        assertThat(top.path("fusedScore").asDouble()).isGreaterThan(0.0);

        // 第二名只被向量路命中：keywordRank 为 null
        JsonNode second = results.get(1);
        assertThat(second.path("vectorRank").asInt()).isEqualTo(2);
        assertThat(second.path("keywordRank").isNull()).isTrue();
        assertThat(top.path("fusedScore").asDouble()).isGreaterThan(second.path("fusedScore").asDouble());
    }

    @Test
    void search_deployQuery_ranksDeployDocFirst() throws Exception {
        JsonNode results = search("部署环境变量", 5).path("data").path("results");

        JsonNode top = results.get(0);
        assertThat(top.path("documentName").asText()).isEqualTo("部署手册.md");
        assertThat(top.path("vectorRank").asInt()).isEqualTo(1);
        assertThat(top.path("keywordRank").asInt()).isEqualTo(1);
    }

    @Test
    void search_noKeywordMatch_stillReturnsVectorCandidates() throws Exception {
        JsonNode results = search("zzzqqqwww", 5).path("data").path("results");

        assertThat(results.size()).isGreaterThanOrEqualTo(3);
        for (JsonNode result : results) {
            assertThat(result.path("keywordRank").isNull()).isTrue();
            assertThat(result.path("vectorRank").asInt()).isPositive();
        }
    }

    @Test
    void search_topKLimit_appliesAndClampsRequest() throws Exception {
        assertThat(search("评测指标", 1).path("data").path("results").size()).isEqualTo(1);
        // topK 超出上限时被夹到 20，不会报错
        assertThat(search("评测指标", 999).path("data").path("results").size()).isEqualTo(3);
    }

    @Test
    void search_blankQuery_returns400() throws Exception {
        MvcResult result = mockMvc.perform(post("/api/search")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"query\":\"   \"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isBadRequest())
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsByteArray());
        assertThat(body.path("code").asInt()).isEqualTo(400);
        assertThat(body.path("message").asText()).isEqualTo("查询内容不能为空");
    }

    private JsonNode search(String query, Integer topK) throws Exception {
        String body = "{\"query\":\"" + query + "\",\"topK\":" + topK + "}";
        MvcResult result = mockMvc.perform(post("/api/search")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andReturn();
        return objectMapper.readTree(result.getResponse().getContentAsByteArray());
    }

    private long insertDocument(String name) {
        Long id = jdbcTemplate.queryForObject("""
                INSERT INTO document (original_name, storage_key, content_type, size_bytes, status, embedded_at)
                VALUES (?, 'documents/itest.pdf', 'text/markdown', 10, 'EMBEDDED', now())
                RETURNING id
                """, Long.class, name);
        assertThat(id).isNotNull();
        return id;
    }

    private void insertChunk(long documentId, int chunkIndex, String content, String heading, float[] vector) {
        jdbcTemplate.update("""
                INSERT INTO document_chunk (document_id, chunk_index, content, token_count, metadata, embedding)
                VALUES (?, ?, ?, 10, CAST(? AS jsonb), CAST(? AS vector))
                """, documentId, chunkIndex, content,
                "{\"heading\":\"" + heading + "\"}", VectorFormatter.toPgVectorLiteral(vector));
    }

    private static float[] oneHot(int dimension) {
        float[] vector = new float[EMBEDDING_DIMENSIONS];
        vector[dimension] = 1.0f;
        return vector;
    }

    /** 内存版 FileStorage：测试用，不访问真实 OSS。 */
    static final class InMemoryFileStorage implements FileStorage {

        private final Map<String, byte[]> objects = new ConcurrentHashMap<>();

        @Override
        public String store(InputStream in, String originalName, long sizeBytes, String contentType) {
            String extension = extensionOf(originalName);
            String key = "documents/" + UUID.randomUUID() + (extension.isEmpty() ? "" : "." + extension);
            try (in) {
                objects.put(key, in.readAllBytes());
            } catch (IOException e) {
                throw new UncheckedIOException(e);
            }
            return key;
        }

        @Override
        public InputStream open(String key) {
            byte[] data = objects.get(key);
            if (data == null) {
                throw new IllegalStateException("对象不存在: " + key);
            }
            return new ByteArrayInputStream(data);
        }

        @Override
        public void delete(String key) {
            objects.remove(key);
        }

        private static String extensionOf(String fileName) {
            int dot = fileName.lastIndexOf('.');
            if (dot < 0 || dot == fileName.length() - 1) {
                return "";
            }
            return fileName.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
        }
    }

    /**
     * 按查询关键词映射到固定维度的桩向量：命中多少主题落到对应维度，便于断言排序。
     */
    static final class StubEmbeddingClient implements EmbeddingClient {

        @Override
        public int dimensions() {
            return EMBEDDING_DIMENSIONS;
        }

        @Override
        public List<float[]> embedAll(List<String> texts) {
            List<float[]> vectors = new ArrayList<>(texts.size());
            for (String text : texts) {
                float[] vector = new float[EMBEDDING_DIMENSIONS];
                boolean matched = false;
                if (text != null && (text.contains("评测") || text.contains("指标") || text.contains("Recall"))) {
                    vector[0] = 1.0f;
                    matched = true;
                }
                if (text != null && (text.contains("部署") || text.contains("环境变量"))) {
                    vector[1] = 1.0f;
                    matched = true;
                }
                if (!matched) {
                    vector[2] = 1.0f;
                }
                vectors.add(vector);
            }
            return vectors;
        }
    }
}
