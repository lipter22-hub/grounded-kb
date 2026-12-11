package com.zhiyuan.kb.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.document.entity.DocumentEntity;
import com.zhiyuan.kb.document.mapper.DocumentMapper;
import com.zhiyuan.kb.storage.FileStorage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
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
 * 端到端集成测试：真实 PostgreSQL(pgvector) 容器 + Flyway + 上传接口 + 元数据入库。
 *
 * <p>文件存储替换为内存实现（{@link InMemoryFileStorage}），不访问真实阿里云 OSS；
 * 本机没有 Docker 时整类自动跳过，不影响单元测试。</p>
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = "app.oss.enabled=false")
@AutoConfigureMockMvc
class DocumentUploadIntegrationTest {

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
    static class InMemoryStorageConfig {

        @Bean
        @Primary
        FileStorage inMemoryFileStorage() {
            return new InMemoryFileStorage();
        }
    }

    @Test
    void flyway_createsTablesAndVectorExtension() {
        Integer tableCount = jdbcTemplate.queryForObject("""
                SELECT count(*) FROM information_schema.tables
                WHERE table_schema = 'public'
                  AND table_name IN ('document', 'document_chunk', 'qa_session')
                """, Integer.class);
        assertThat(tableCount).isEqualTo(3);

        String vectorExtension = jdbcTemplate.queryForObject(
                "SELECT extname FROM pg_extension WHERE extname = 'vector'", String.class);
        assertThat(vectorExtension).isEqualTo("vector");

        Integer appliedMigrations = jdbcTemplate.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE success = true", Integer.class);
        assertThat(appliedMigrations).isGreaterThanOrEqualTo(1);
    }

    @Test
    void upload_validFile_persistsFileAndMetadata() throws Exception {
        byte[] content = "# 知源知识库\n\nDay 1 上传验收。".getBytes(StandardCharsets.UTF_8);
        MockMultipartFile file = new MockMultipartFile(
                "file", "验收文档.md", "text/markdown", content);

        MvcResult result = mockMvc.perform(multipart("/api/documents").file(file))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.originalName").value("验收文档.md"))
                .andExpect(jsonPath("$.data.status").value("UPLOADED"))
                .andReturn();

        JsonNode body = objectMapper.readTree(result.getResponse().getContentAsString(StandardCharsets.UTF_8));
        long documentId = body.path("data").path("id").asLong();
        assertThat(documentId).isPositive();

        DocumentEntity entity = documentMapper.selectById(documentId);
        assertThat(entity).isNotNull();
        assertThat(entity.getOriginalName()).isEqualTo("验收文档.md");
        assertThat(entity.getSizeBytes()).isEqualTo(content.length);
        assertThat(entity.getStatus()).isEqualTo("UPLOADED");

        // OSS 对象 key 应写入元数据，且通过 FileStorage 能读回原文
        String key = entity.getStorageKey();
        assertThat(key).startsWith("documents/");
        assertThat(readAllBytes(fileStorage.open(key))).isEqualTo(content);
    }

    @Test
    void upload_pathTraversalFileName_sanitizedBeforeStore() throws Exception {
        MockMultipartFile file = new MockMultipartFile(
                "file", "../../evil.pdf", "application/pdf", "%PDF".getBytes(StandardCharsets.UTF_8));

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
}
