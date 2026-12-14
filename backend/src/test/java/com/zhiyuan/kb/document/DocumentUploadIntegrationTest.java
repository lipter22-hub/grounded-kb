package com.zhiyuan.kb.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.delete;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.document.entity.DocumentEntity;
import com.zhiyuan.kb.document.mapper.DocumentMapper;
import com.zhiyuan.kb.embedding.EmbeddingClient;
import com.zhiyuan.kb.embedding.EmbeddingException;
import com.zhiyuan.kb.storage.FileStorage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.web.MockMultipartFile;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 端到端集成测试：真实 PostgreSQL(pgvector) 容器 + Flyway + 上传 → 异步解析 → 切块 → 向量化 → 查询接口。
 *
 * <p>文件存储替换为内存实现（{@link InMemoryFileStorage}），向量化替换为桩实现
 * （{@link StubEmbeddingClient}），不访问真实阿里云 OSS / DashScope；
 * 本机没有 Docker 时整类自动跳过，不影响单元测试。</p>
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "app.oss.enabled=false",
        "app.embedding.enabled=false",
        "app.rerank.enabled=false",
        "app.chat.enabled=false"})
@AutoConfigureMockMvc
class DocumentUploadIntegrationTest {

    private static final int ASYNC_TIMEOUT_SECONDS = 15;

    private static final int EMBEDDING_DIMENSIONS = 1024;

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
    private DocumentMapper documentMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private FileStorage fileStorage;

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

    @Test
    void flyway_createsTablesAndVectorExtension() {
        Integer tableCount = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM information_schema.tables
                WHERE table_schema = 'public'
                  AND table_name IN ('document', 'document_chunk')
                """, Integer.class);
        assertThat(tableCount).isEqualTo(2);

        // V4 已删除未使用的 qa_session 预留表
        Integer qaSessionCount = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM information_schema.tables
                WHERE table_schema = 'public' AND table_name = 'qa_session'
                """, Integer.class);
        assertThat(qaSessionCount).isZero();

        String vectorExtension = jdbcTemplate.queryForObject(
                "SELECT extname FROM pg_extension WHERE extname = 'vector'", String.class);
        assertThat(vectorExtension).isEqualTo("vector");

        Integer appliedMigrations = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE success = true", Integer.class);
        assertThat(appliedMigrations).isGreaterThanOrEqualTo(3);

        // V2：stored_path → storage_key；V3：加 embedded_at + HNSW 索引
        Integer passedV2 = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM flyway_schema_history WHERE version = '2' AND success = true
                """, Integer.class);
        assertThat(passedV2).isEqualTo(1);
        Integer passedV3 = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM flyway_schema_history WHERE version = '3' AND success = true
                """, Integer.class);
        assertThat(passedV3).isEqualTo(1);
        Integer embeddedAtIndex = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM pg_indexes
                WHERE tablename = 'document_chunk' AND indexname = 'idx_document_chunk_embedding'
                """, Integer.class);
        assertThat(embeddedAtIndex).isEqualTo(1);
    }

    @Test
    void upload_markdown_parsedChunkedAndEmbedded() throws Exception {
        String text = "# 知源知识库\n\nDay 1 上传验收。";
        byte[] content = text.getBytes(StandardCharsets.UTF_8);
        long documentId = uploadAndGetId(new MockMultipartFile(
                "file", "验收文档.md", "text/markdown", content));

        DocumentEntity entity = awaitStatus(documentId, DocumentStatus.EMBEDDED);
        assertThat(entity.getOriginalName()).isEqualTo("验收文档.md");
        assertThat(entity.getSizeBytes()).isEqualTo(content.length);
        assertThat(entity.getEmbeddedAt()).isNotNull();

        // 原始对象应写入 FileStorage，且能读回原文
        String key = entity.getStorageKey();
        assertThat(key).startsWith("documents/");
        assertThat(readAllBytes(fileStorage.open(key))).isEqualTo(content);

        // 详情接口：状态 EMBEDDED、chunk 数 > 0
        mockMvc.perform(get("/api/documents/{id}", documentId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("EMBEDDED"))
                .andExpect(jsonPath("$.data.chunkCount").value(1));

        // 切块接口：内容与 metadata 来自解析器
        mockMvc.perform(get("/api/documents/{id}/chunks", documentId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.total").value(1))
                .andExpect(jsonPath("$.data.items[0].chunkIndex").value(0))
                .andExpect(jsonPath("$.data.items[0].content").value("Day 1 上传验收。"))
                .andExpect(jsonPath("$.data.items[0].metadata").value(org.hamcrest.Matchers.containsString("知源知识库")));

        // 向量已落库：数量 = chunk 数、维度 = 1024
        Integer embeddedChunks = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM document_chunk
                WHERE document_id = ? AND embedding IS NOT NULL
                """, Integer.class, documentId);
        assertThat(embeddedChunks).isEqualTo(1);
        Integer dimensions = jdbcTemplate.queryForObject("""
                SELECT vector_dims(embedding) FROM document_chunk
                WHERE document_id = ? ORDER BY chunk_index LIMIT 1
                """, Integer.class, documentId);
        assertThat(dimensions).isEqualTo(EMBEDDING_DIMENSIONS);

        // 列表接口应包含该文档
        JsonNode list = objectMapper.readTree(mockMvc.perform(get("/api/documents"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(containsDocument(list.path("data"), documentId)).isTrue();
    }

    @Test
    void upload_pdfWithInvalidMagicBytes_returns400() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "fake.pdf", "application/pdf", "not-a-pdf".getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(multipart("/api/documents").file(file))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value(org.hamcrest.Matchers.containsString("文件内容与扩展名不符")));
    }

    @Test
    void upload_brokenPdf_marksDocumentFailed() throws Exception {
        // 文件头是合法 PDF，但内容损坏 → 通过第一道校验，由解析器兜底失败
        long documentId = uploadAndGetId(new MockMultipartFile(
                "file", "broken.pdf", "application/pdf", "%PDF-1.7 broken".getBytes(StandardCharsets.UTF_8)));

        DocumentEntity failed = awaitStatus(documentId, DocumentStatus.FAILED);
        assertThat(failed.getErrorMessage()).isNotBlank();

        mockMvc.perform(get("/api/documents/{id}", documentId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.status").value("FAILED"))
                .andExpect(jsonPath("$.data.chunkCount").value(0))
                .andExpect(jsonPath("$.data.errorMessage").isNotEmpty());
    }

    @Test
    void upload_embeddingFailure_marksDocumentFailed() throws Exception {
        String text = "embedding-fail 的文本";
        long documentId = uploadAndGetId(new MockMultipartFile(
                "file", "embedding-fail.txt", "text/plain", text.getBytes(StandardCharsets.UTF_8)));

        DocumentEntity failed = awaitStatus(documentId, DocumentStatus.FAILED);
        assertThat(failed.getErrorMessage()).contains("向量化失败");

        // 切块已落库（CHUNKED 先提交），但向量为空，状态不再前进
        Long chunkCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM document_chunk WHERE document_id = ?", Long.class, documentId);
        assertThat(chunkCount).isPositive();
        Integer embeddedChunks = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM document_chunk
                WHERE document_id = ? AND embedding IS NOT NULL
                """, Integer.class, documentId);
        assertThat(embeddedChunks).isZero();
    }

    @Test
    void reparse_failedDocument_succeeds() throws Exception {
        String text = "# 标题\n\n重试后成功解析。";
        long documentId = uploadAndGetId(new MockMultipartFile(
                "file", "retry.md", "text/markdown", text.getBytes(StandardCharsets.UTF_8)));
        awaitStatus(documentId, DocumentStatus.EMBEDDED);

        // 手动把状态改成 FAILED，模拟一次失败后的重试
        jdbcTemplate.update("UPDATE document SET status = 'FAILED', error_message = '手动模拟失败' WHERE id = ?",
                documentId);

        mockMvc.perform(post("/api/documents/{id}/parse", documentId))
                .andExpect(status().isOk());

        awaitStatus(documentId, DocumentStatus.EMBEDDED);
        Long chunkCount = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM document_chunk WHERE document_id = ?", Long.class, documentId);
        Integer embeddedChunks = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM document_chunk
                WHERE document_id = ? AND embedding IS NOT NULL
                """, Integer.class, documentId);
        assertThat(chunkCount).isPositive();
        assertThat(embeddedChunks.longValue()).isEqualTo(chunkCount);
    }

    @Test
    void reparse_embeddedDocument_returns409() throws Exception {
        long documentId = uploadAndGetId(new MockMultipartFile(
                "file", "conflict.md", "text/markdown", "# 标题\n\n已经切块完成。".getBytes(StandardCharsets.UTF_8)));
        awaitStatus(documentId, DocumentStatus.EMBEDDED);

        mockMvc.perform(post("/api/documents/{id}/parse", documentId))
                .andExpect(status().isConflict())
                .andExpect(jsonPath("$.code").value(409));
    }

    @Test
    void deleteDocument_removesMetadataChunksAndStoredFile() throws Exception {
        String text = "# 待删除文档\n\n删除后不应再出现在列表与详情中。";
        byte[] content = text.getBytes(StandardCharsets.UTF_8);
        long documentId = uploadAndGetId(new MockMultipartFile(
                "file", "delete-me.md", "text/markdown", content));
        DocumentEntity entity = awaitStatus(documentId, DocumentStatus.EMBEDDED);
        String storageKey = entity.getStorageKey();
        assertThat(readAllBytes(fileStorage.open(storageKey))).isEqualTo(content);

        // DELETE 成功：统一响应 code=200
        mockMvc.perform(delete("/api/documents/{id}", documentId))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.message").value("success"));

        // 详情 404
        mockMvc.perform(get("/api/documents/{id}", documentId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));

        // 列表不再包含该文档
        JsonNode list = objectMapper.readTree(mockMvc.perform(get("/api/documents"))
                .andExpect(status().isOk())
                .andReturn().getResponse().getContentAsString(StandardCharsets.UTF_8));
        assertThat(containsDocument(list.path("data"), documentId)).isFalse();

        // 切块与文档行均已删除
        Integer chunks = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM document_chunk WHERE document_id = ?", Integer.class, documentId);
        assertThat(chunks).isZero();
        Integer documents = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM document WHERE id = ?", Integer.class, documentId);
        assertThat(documents).isZero();

        // 存储文件已删除
        assertThatThrownBy(() -> fileStorage.open(storageKey))
                .isInstanceOf(IllegalStateException.class);

        // 重复删除返回 404
        mockMvc.perform(delete("/api/documents/{id}", documentId))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.code").value(404));
    }

    @Test
    void upload_pathTraversalFileName_sanitizedBeforeStore() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "../../evil.pdf", "application/pdf", "%PDF-1.7 fake".getBytes(StandardCharsets.UTF_8));

        mockMvc.perform(multipart("/api/documents").file(file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.data.originalName").value("evil.pdf"));
    }

    @Test
    void upload_emptyFile_returns400() throws Exception {
        MockMultipartFile file = new MockMultipartFile("file", "empty.txt", "text/plain", new byte[0]);

        mockMvc.perform(multipart("/api/documents").file(file))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.code").value(400))
                .andExpect(jsonPath("$.message").value("文件不能为空"));
    }

    @Test
    void upload_unsupportedType_returns415() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "virus.exe", "application/octet-stream", new byte[]{1, 2, 3});

        mockMvc.perform(multipart("/api/documents").file(file))
                .andExpect(status().isUnsupportedMediaType())
                .andExpect(jsonPath("$.code").value(415));
    }

    private long uploadAndGetId(MockMultipartFile file) throws Exception {
        MvcResult result = mockMvc.perform(multipart("/api/documents").file(file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.status").value("UPLOADED"))
                .andReturn();
        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        long documentId = body.path("data").path("id").asLong();
        assertThat(documentId).isPositive();
        return documentId;
    }

    /** 轮询等待文档进入期望状态，超时则失败并带上当前状态。 */
    private DocumentEntity awaitStatus(long documentId, String expected) throws InterruptedException {
        long deadline = System.nanoTime() + ASYNC_TIMEOUT_SECONDS * 1_000_000_000L;
        DocumentEntity entity = documentMapper.selectById(documentId);
        while (System.nanoTime() < deadline) {
            entity = documentMapper.selectById(documentId);
            if (entity != null && expected.equals(entity.getStatus())) {
                return entity;
            }
            Thread.sleep(200);
        }
        throw new AssertionError("等待文档状态超时，期望=" + expected
                + "，实际=" + (entity == null ? "null" : entity.getStatus()));
    }

    private static boolean containsDocument(JsonNode array, long documentId) {
        for (JsonNode node : array) {
            if (node.path("id").asLong() == documentId) {
                return true;
            }
        }
        return false;
    }

    private static byte[] readAllBytes(InputStream in) {
        try (in) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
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
     * 桩版向量化：固定 1024 维、按文本 hash 填满同一数值，便于断言「已写入且维度正确」。
     * 文本包含 {@code embedding-fail} 时模拟向量化失败。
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
                if (text != null && text.contains("embedding-fail")) {
                    throw new EmbeddingException("向量化失败(测试)");
                }
                float[] vector = new float[EMBEDDING_DIMENSIONS];
                Arrays.fill(vector, Math.floorMod(text == null ? 0 : text.hashCode(), 100) / 100.0f);
                vectors.add(vector);
            }
            return vectors;
        }
    }
}
