package com.zhiyuan.kb.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.reset;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.request;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.cache.AnswerCache;
import com.zhiyuan.kb.cache.CachedAnswer;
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

    @Autowired
    private AnswerCache answerCache;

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

        /** 内存版 AnswerCache：验证缓存命中/拒答缓存路径；NoOp 实现下永远 miss。 */
        @Bean
        @Primary
        AnswerCache inMemoryAnswerCache() {
            return new InMemoryAnswerCache();
        }
    }

    @BeforeEach
    void setUp() {
        reset(rerankClient, llmClient);
        answerCache.bumpVersion();
        jdbcTemplate.update("DELETE FROM chat_message");
        jdbcTemplate.update("DELETE FROM conversation");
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

    // ---------------------------------------------------------------- 多轮会话（B 策略：无 conversationId 也建会话）

    @Test
    void chat_withoutConversationId_createsConversationAndFollowUpUsesHistoryAndRewrite() throws Exception {
        when(rerankClient.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankHit(0, 0.9), new RerankHit(1, 0.35)));
        when(llmClient.complete(anyString(), anyString())).thenAnswer(invocation -> {
            String systemPrompt = invocation.getArgument(0);
            if (ChatService.REWRITE_SYSTEM_PROMPT.equals(systemPrompt)) {
                return "Recall@5 和 MRR 怎么计算，以及它怎么衡量检索效果？";
            }
            return "Recall@5 衡量是否召回相关文档[1]。";
        });

        // 第一问：不带 conversationId → 会话开启时自动创建会话并返回真实数字 id，无历史 → 不改写
        MvcResult first = mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"Recall@k 和 MRR 怎么计算\"}"
                                .getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode firstData = objectMapper.readTree(first.getResponse().getContentAsByteArray()).path("data");
        assertThat(firstData.path("refused").asBoolean()).isFalse();
        assertThat(firstData.path("cached").asBoolean()).isFalse();
        assertThat(firstData.path("conversationId").isTextual()).isTrue();
        long conversationId = firstData.path("conversationId").asLong();
        assertThat(conversationId).isPositive();
        assertThat(firstData.path("rewrittenQuery").isNull()).isTrue();
        assertThat(firstData.path("citations").size()).isEqualTo(2);

        // 第二问：带真实 id → 命中会话历史 → 触发 Query Rewrite 并带历史回答
        MvcResult second = mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(("{\"question\":\"它怎么衡量？\",\"conversationId\":\"" + conversationId + "\"}")
                                .getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode secondData = objectMapper.readTree(second.getResponse().getContentAsByteArray()).path("data");
        assertThat(secondData.path("conversationId").asLong()).isEqualTo(conversationId);
        assertThat(secondData.path("rewrittenQuery").asText())
                .isEqualTo("Recall@5 和 MRR 怎么计算，以及它怎么衡量检索效果？");
        assertThat(secondData.path("cached").asBoolean()).isFalse();
        assertThat(secondData.path("refused").asBoolean()).isFalse();
        assertThat(secondData.path("answer").asText()).isEqualTo("Recall@5 衡量是否召回相关文档[1]。");

        // 第三问：非法/旧数据 conversationId（非数字）→ 宽容处理：新建会话并返回真实 id，不改写
        MvcResult third = mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"question\":\"部署需要什么环境变量\",\"conversationId\":\"not-a-number\"}"
                                .getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode thirdData = objectMapper.readTree(third.getResponse().getContentAsByteArray()).path("data");
        assertThat(thirdData.path("conversationId").isTextual()).isTrue();
        long thirdConversationId = thirdData.path("conversationId").asLong();
        assertThat(thirdConversationId).isPositive().isNotEqualTo(conversationId);
        assertThat(thirdData.path("rewrittenQuery").isNull()).isTrue();

        // LLM 调用顺序：第一问回答 → 第二问改写 → 第二问回答 → 第三问回答
        ArgumentCaptor<String> systemCaptor = ArgumentCaptor.forClass(String.class);
        ArgumentCaptor<String> userCaptor = ArgumentCaptor.forClass(String.class);
        verify(llmClient, times(4)).complete(systemCaptor.capture(), userCaptor.capture());
        List<String> systems = systemCaptor.getAllValues();
        List<String> users = userCaptor.getAllValues();
        assertThat(systems.get(1)).isEqualTo(ChatService.REWRITE_SYSTEM_PROMPT);
        assertThat(systems.get(0)).isNotEqualTo(ChatService.REWRITE_SYSTEM_PROMPT);
        assertThat(systems.get(2)).isNotEqualTo(ChatService.REWRITE_SYSTEM_PROMPT);
        assertThat(systems.get(3)).isNotEqualTo(ChatService.REWRITE_SYSTEM_PROMPT);
        // 改写请求带历史与当前追问
        assertThat(users.get(1))
                .contains("【历史对话】", "用户：Recall@k 和 MRR 怎么计算", "助手：Recall@5 衡量是否召回相关文档[1]。",
                        "【当前问题】", "它怎么衡量？");
        // 第二问的回答 prompt：带历史 + 改写后的问题
        assertThat(users.get(2))
                .contains("【资料】", "【历史对话】", "用户：Recall@k 和 MRR 怎么计算",
                        "【问题】", "Recall@5 和 MRR 怎么计算，以及它怎么衡量检索效果？");

        // GET /api/conversations/{id} 可恢复两轮消息与元数据（前端刷新恢复用）
        MvcResult detailResult = mockMvc.perform(get("/api/conversations/" + conversationId))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode detail = objectMapper.readTree(detailResult.getResponse().getContentAsByteArray()).path("data");
        assertThat(detail.path("conversationId").asLong()).isEqualTo(conversationId);
        JsonNode messages = detail.path("messages");
        assertThat(messages.size()).isEqualTo(4);
        assertThat(messages.get(0).path("role").asText()).isEqualTo("user");
        assertThat(messages.get(0).path("content").asText()).isEqualTo("Recall@k 和 MRR 怎么计算");
        assertThat(messages.get(0).path("citations").size()).isEqualTo(0);
        assertThat(messages.get(0).path("refused").isMissingNode() || messages.get(0).path("refused").isNull()).isTrue();
        assertThat(messages.get(1).path("role").asText()).isEqualTo("assistant");
        assertThat(messages.get(1).path("content").asText()).isEqualTo("Recall@5 衡量是否召回相关文档[1]。");
        assertThat(messages.get(1).path("refused").asBoolean()).isFalse();
        assertThat(messages.get(1).path("cached").asBoolean()).isFalse();
        assertThat(messages.get(1).path("citations").size()).isEqualTo(2);
        assertThat(messages.get(1).path("citations").get(0).path("documentName").asText()).isEqualTo("评测体系.md");
        assertThat(messages.get(2).path("role").asText()).isEqualTo("user");
        assertThat(messages.get(2).path("content").asText()).isEqualTo("它怎么衡量？");
        assertThat(messages.get(3).path("role").asText()).isEqualTo("assistant");
        assertThat(messages.get(3).path("rewrittenQuery").asText())
                .isEqualTo("Recall@5 和 MRR 怎么计算，以及它怎么衡量检索效果？");
        assertThat(messages.get(3).path("cached").asBoolean()).isFalse();
    }

    // ---------------------------------------------------------------- 问答缓存（内存版 AnswerCache）

    @Test
    void chat_answerCacheHit_replaysAnswerWithoutRetrievalOrLlm() throws Exception {
        when(rerankClient.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankHit(0, 0.9), new RerankHit(1, 0.35)));
        when(llmClient.complete(anyString(), anyString())).thenReturn("Recall@5 衡量是否召回相关文档[1]。");

        String body = "{\"question\":\"Recall@k 和 MRR 怎么计算\"}";
        MvcResult first = mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode firstData = objectMapper.readTree(first.getResponse().getContentAsByteArray()).path("data");
        assertThat(firstData.path("cached").asBoolean()).isFalse();
        assertThat(firstData.path("refused").asBoolean()).isFalse();
        assertThat(firstData.path("answer").asText()).isEqualTo("Recall@5 衡量是否召回相关文档[1]。");

        // 相同问题（单轮、无历史）再问一次：命中缓存，直接回放答案与引用
        MvcResult second = mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode secondData = objectMapper.readTree(second.getResponse().getContentAsByteArray()).path("data");
        assertThat(secondData.path("cached").asBoolean()).isTrue();
        assertThat(secondData.path("refused").asBoolean()).isFalse();
        assertThat(secondData.path("answer").asText()).isEqualTo("Recall@5 衡量是否召回相关文档[1]。");
        assertThat(secondData.path("citations").size()).isEqualTo(2);
        assertThat(secondData.path("citations").get(0).path("documentName").asText()).isEqualTo("评测体系.md");
        // 无 conversationId 时各自新建会话（缓存键只与问题/历史/topK 有关）
        assertThat(secondData.path("conversationId").asLong()).isPositive()
                .isNotEqualTo(firstData.path("conversationId").asLong());

        // 命中缓存：不重新检索、不重新调用大模型
        verify(rerankClient, times(1)).rerank(anyString(), anyList(), anyInt());
        verify(llmClient, times(1)).complete(anyString(), anyString());
    }

    @Test
    void chat_refusedAnswerIsCached_replaysRefusalWithoutRetrievalOrLlm() throws Exception {
        when(rerankClient.rerank(anyString(), anyList(), anyInt()))
                .thenReturn(List.of(new RerankHit(0, 0.01)));

        String body = "{\"question\":\"今天天气怎么样\"}";
        MvcResult first = mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode firstData = objectMapper.readTree(first.getResponse().getContentAsByteArray()).path("data");
        assertThat(firstData.path("refused").asBoolean()).isTrue();
        assertThat(firstData.path("cached").asBoolean()).isFalse();
        assertThat(firstData.path("answer").asText()).isEqualTo(ChatService.REFUSAL_ANSWER);

        // 拒答也缓存：再次提问命中缓存，直接回放拒答，不检索、不调 LLM
        MvcResult second = mockMvc.perform(post("/api/chat")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content(body.getBytes(StandardCharsets.UTF_8)))
                .andExpect(status().isOk())
                .andReturn();
        JsonNode secondData = objectMapper.readTree(second.getResponse().getContentAsByteArray()).path("data");
        assertThat(secondData.path("refused").asBoolean()).isTrue();
        assertThat(secondData.path("cached").asBoolean()).isTrue();
        assertThat(secondData.path("answer").asText()).isEqualTo(ChatService.REFUSAL_ANSWER);

        verify(rerankClient, times(1)).rerank(anyString(), anyList(), anyInt());
        verifyNoInteractions(llmClient);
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

    /** 内存版 AnswerCache：键 = question + historyPrompt + topK；bumpVersion 清空，便于测试隔离。 */
    static final class InMemoryAnswerCache implements AnswerCache {

        private final Map<String, CachedAnswer> entries = new ConcurrentHashMap<>();

        @Override
        public CachedAnswer get(String question, String historyPrompt, int topK) {
            return entries.get(key(question, historyPrompt, topK));
        }

        @Override
        public void put(String question, String historyPrompt, int topK, CachedAnswer answer) {
            if (answer != null) {
                entries.put(key(question, historyPrompt, topK), answer);
            }
        }

        @Override
        public void bumpVersion() {
            entries.clear();
        }

        private static String key(String question, String historyPrompt, int topK) {
            return (question == null ? "" : question) + '\u0000'
                    + (historyPrompt == null ? "" : historyPrompt) + '\u0000' + topK;
        }
    }
}
