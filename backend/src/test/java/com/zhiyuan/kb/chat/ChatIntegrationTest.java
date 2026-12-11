package com.zhiyuan.kb.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.embedding.EmbeddingClient;
import com.zhiyuan.kb.embedding.VectorFormatter;
import com.zhiyuan.kb.rerank.RerankClient;
import com.zhiyuan.kb.rerank.RerankHit;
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
import java.util.function.Consumer;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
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
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 问答链路集成测试：真实 PostgreSQL(pgvector) 容器 + Flyway，用桩替换 Embedding/Rerank/LLM，
 * 验证「检索 → Rerank → 引用编号 → 拒答 → SSE」整条链路。没有 Docker 时整类自动跳过。
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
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
class ChatIntegrationTest {

    private static final int EMBEDDING_DIMENSIONS = 1024;

    private static final String EVAL_CONTENT = "评测指标：Recall@5、MRR、引用准确率；用评测集对比不同检索策略。";
    private static final String DEPLOY_CONTENT = "部署需要设置环境变量 DB_URL、DASHSCOPE_API_KEY；服务端口 8080。";
    private static final String MISC_CONTENT = "这是一段与主题无关的内容。";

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

    @MockitoBean
    private RerankClient rerankClient;

    @MockitoBean
    private LlmClient llmClient;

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
        reset(rerankClient, llmClient);
        jdbcTemplate.update("DELETE FROM document_chunk");
        jdbcTemplate.update("DELETE FROM document");
        long evalDoc = insertDocument("评测体系.md");
        long deployDoc = insertDocument("部署手册.md");
        long miscDoc = insertDocument("杂项.md");
        insertChunk(evalDoc, 0, EVAL_CONTENT, "评测指标定义", oneHot(0));
        insertChunk(deployDoc, 0, DEPLOY_CONTENT, "部署", oneHot(1));
        insertChunk(miscDoc, 0, MISC_CONTENT, "其它", oneHot(2));
    }

    @Test
    void chat_returnsAnswerWithCitations() throws Exception {
        when(rerankClient.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankHit(0, 0.9), new RerankHit(1, 0.35)));
        when(llmClient.complete(anyString(), anyString()))
                .thenReturn("Recall@5 衡量是否召回相关文档[1]，MRR 衡量首个相关结果的位置[1]。");

        MvcResult result = mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"Recall@k 和 MRR 怎么计算\"}"
                                .getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsByteArray());
        JsonNode data = body.path("data");
        assertThat(body.path("code").asInt()).isEqualTo(200);
        assertThat(data.path("refused").asBoolean()).isFalse();
        assertThat(data.path("answer").asText()).contains("[1]");
        assertThat(data.path("citations").size()).isEqualTo(2);
        assertThat(data.path("citations").get(0).path("documentName").asText()).isEqualTo("评测体系.md");
        assertThat(data.path("citations").get(0).path("index").asInt()).isEqualTo(1);

        ArgumentCaptor<String> userPrompt = ArgumentCaptor.forClass(String.class);
        verify(llmClient).complete(anyString(), userPrompt.capture());
        assertThat(userPrompt.getValue()).contains("【资料】", "评测指标", "【问题】");
    }

    @Test
    void chat_irrelevantQuestion_refusesWithoutCallingLlm() throws Exception {
        when(rerankClient.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankHit(0, 0.01)));

        MvcResult result = mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"今天天气怎么样\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsByteArray()).path("data");
        assertThat(data.path("refused").asBoolean()).isTrue();
        assertThat(data.path("answer").asText()).isEqualTo(ChatService.REFUSAL_ANSWER);
        verifyNoInteractions(llmClient);
    }

    @Test
    void chat_llmSaysNotFound_marksRefused() throws Exception {
        when(rerankClient.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankHit(0, 0.9)));
        when(llmClient.complete(anyString(), anyString())).thenReturn(ChatService.REFUSAL_ANSWER);

        MvcResult result = mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"今天天气怎么样\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andReturn();

        JsonNode data = objectMapper.readTree(result.getResponse().getContentAsByteArray()).path("data");
        assertThat(data.path("refused").asBoolean()).isTrue();
        assertThat(data.path("answer").asText()).isEqualTo(ChatService.REFUSAL_ANSWER);
    }

    @Test
    void chat_blankQuestion_returns400() throws Exception {
        mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"  \"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isBadRequest());
    }

    @Test
    void chatStream_emitsMetaTokenDoneEvents() throws Exception {
        when(rerankClient.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankHit(0, 0.9)));
        doAnswer(invocation -> {
            Consumer<String> onDelta = invocation.getArgument(2);
            onDelta.accept("你");
            onDelta.accept("好");
            return null;
        }).when(llmClient).stream(anyString(), anyString(), any());

        MvcResult result = mockMvc.perform(post("/api/chat/stream")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"Recall@k 怎么算\"}".getBytes(StandardCharsets.UTF_8)))
                .andExpect(request().asyncStarted())
                .andReturn();
        result.getAsyncResult(10_000);
        mockMvc.perform(asyncDispatch(result)).andExpect(status().isOk());

        String content = result.getResponse().getContentAsString(StandardCharsets.UTF_8);
        assertThat(content).contains("event:meta", "event:token", "event:done", "\"answer\":\"你好\"");
    }

    // ---------------------------------------------------------------- helpers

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

    /** 按查询关键词映射到固定维度的桩向量：命中主题落到对应维度，便于断言排序。 */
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
