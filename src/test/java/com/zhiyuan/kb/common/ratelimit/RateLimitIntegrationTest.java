package com.zhiyuan.kb.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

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
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Primary;
import org.springframework.http.MediaType;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;

/**
 * 限流端到端测试：真实 MVC 上下文 + 低阈值配置，验证 429 统一响应、Retry-After 与分组阈值。
 */
@Testcontainers(disabledWithoutDocker = true)
@SpringBootTest(properties = {
        "app.oss.enabled=false",
        "app.embedding.enabled=false",
        "app.rerank.enabled=false",
        "app.chat.enabled=false",
        "app.rate-limit.default-limit=2",
        "app.rate-limit.chat-limit=1",
        "app.rate-limit.window-seconds=60"})
@AutoConfigureMockMvc
class RateLimitIntegrationTest {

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

    @Test
    void defaultGroupReturns429AfterLimit() throws Exception {
        mockMvc.perform(get("/api/documents")).andExpect(status().isOk());
        mockMvc.perform(get("/api/documents")).andExpect(status().isOk());

        MvcResult result = mockMvc.perform(get("/api/documents"))
                .andExpect(status().isTooManyRequests())
                .andExpect(jsonPath("$.code").value(429))
                .andExpect(jsonPath("$.message").value("请求过于频繁，请稍后再试"))
                .andReturn();

        assertThat(result.getResponse().getHeader("Retry-After")).isEqualTo("60");
    }

    @Test
    void chatGroupUsesStricterLimit() throws Exception {
        // 问答接口被关闭，第一次请求通过过滤器后由 MVC 返回 4xx；第二次请求应被直接限流 429
        mockMvc.perform(post("/api/chat").contentType(MediaType.APPLICATION_JSON).content("{}"));

        mockMvc.perform(post("/api/chat").contentType(MediaType.APPLICATION_JSON).content("{}"))
                .andExpect(status().isTooManyRequests());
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
