package com.zhiyuan.kb.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.multipart;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.document.entity.DocumentEntity;
import com.zhiyuan.kb.document.mapper.DocumentMapper;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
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
 * 端到端集成测试：真实 PostgreSQL(pgvector) 容器 + Flyway + 上传接口 + 文件落盘 + 元数据入库。
 *
 * <p>本机没有 Docker 时整类自动跳过，不影响单元测试。</p>
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest
@AutoConfigureMockMvc
class DocumentUploadIntegrationTest {

    private static final Path STORAGE_DIR = createStorageDir();

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("pgvector/pgvector:pg17");

    @DynamicPropertySource
    static void registerProperties(DynamicPropertyRegistry registry) {
        registry.add("spring.datasource.url", POSTGRES::getJdbcUrl);
        registry.add("spring.datasource.username", POSTGRES::getUsername);
        registry.add("spring.datasource.password", POSTGRES::getPassword);
        registry.add("app.storage-dir", STORAGE_DIR::toString);
    }

    @Autowired
    private MockMvc mockMvc;

    @Autowired
    private ObjectMapper objectMapper;

    @Autowired
    private DocumentMapper documentMapper;

    @Autowired
    private JdbcTemplate jdbcTemplate;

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

        Path storedPath = Path.of(entity.getStoredPath());
        assertThat(storedPath).exists();
        assertThat(Files.readAllBytes(storedPath)).isEqualTo(content);
        assertThat(storedPath.normalize().startsWith(STORAGE_DIR.toAbsolutePath().normalize())).isTrue();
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

    private static Path createStorageDir() {
        try {
            return Files.createTempDirectory("grounded-kb-test-uploads-");
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
