package com.zhiyuan.kb.document;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import com.zhiyuan.kb.document.service.StaleDocumentRecovery;
import com.zhiyuan.kb.embedding.EmbeddingClient;
import com.zhiyuan.kb.storage.FileStorage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.UncheckedIOException;
import java.util.List;
import java.util.Locale;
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
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 任务恢复与状态汇总集成测试：真实 PostgreSQL 容器，验证启动恢复扫描与 /summary 接口。
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "app.oss.enabled=false",
        "app.embedding.enabled=false",
        "app.rerank.enabled=false",
        "app.chat.enabled=false",
        "app.rate-limit.enabled=false"})
@AutoConfigureMockMvc
class DocumentRecoveryIntegrationTest {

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
    private JdbcTemplate jdbcTemplate;

    @Autowired
    private StaleDocumentRecovery recovery;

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
            return new EmbeddingClient() {
                @Override
                public int dimensions() {
                    return 1024;
                }

                @Override
                public List<float[]> embedAll(List<String> texts) {
                    return List.of();
                }
            };
        }
    }

    @BeforeEach
    void cleanUp() {
        jdbcTemplate.update("DELETE FROM document_chunk");
        jdbcTemplate.update("DELETE FROM document");
    }

    @Test
    void recoverMarksOnlyStaleStatusesAsFailed() {
        insertDocument("a.md", "PARSING");
        insertDocument("b.md", "UPLOADED");
        insertDocument("c.md", "CHUNKED");
        insertDocument("d.md", "EMBEDDED");
        insertDocument("e.md", "FAILED");

        int recovered = recovery.recover();

        assertThat(recovered).isEqualTo(3);
        assertThat(statusOf("a.md")).isEqualTo("FAILED");
        assertThat(errorOf("a.md")).isEqualTo(StaleDocumentRecovery.RECOVERY_MESSAGE);
        assertThat(statusOf("b.md")).isEqualTo("FAILED");
        assertThat(statusOf("c.md")).isEqualTo("FAILED");
        assertThat(statusOf("d.md")).isEqualTo("EMBEDDED");
        assertThat(statusOf("e.md")).isEqualTo("FAILED");
        assertThat(recovery.recover()).isZero();
    }

    @Test
    void summaryEndpointReturnsCountsByStatus() throws Exception {
        insertDocument("a.md", "EMBEDDED");
        insertDocument("b.md", "FAILED");

        mockMvc.perform(get("/api/documents/summary"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.code").value(200))
                .andExpect(jsonPath("$.data.total").value(2))
                .andExpect(jsonPath("$.data.byStatus.EMBEDDED").value(1))
                .andExpect(jsonPath("$.data.byStatus.FAILED").value(1))
                .andExpect(jsonPath("$.data.byStatus.PARSING").value(0));
    }

    // ---------------------------------------------------------------- helpers

    private void insertDocument(String name, String status) {
        jdbcTemplate.update("""
                INSERT INTO document (original_name, storage_key, content_type, size_bytes, status)
                VALUES (?, ?, 'text/markdown', 10, ?)
                """, name, "documents/" + UUID.randomUUID() + ".md", status);
    }

    private String statusOf(String name) {
        return jdbcTemplate.queryForObject("SELECT status FROM document WHERE original_name = ?", String.class, name);
    }

    private String errorOf(String name) {
        return jdbcTemplate.queryForObject("SELECT error_message FROM document WHERE original_name = ?", String.class, name);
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
            return fileName.substring(dot + 1).toLowerCase(Locale.ROOT);
        }
    }
}
