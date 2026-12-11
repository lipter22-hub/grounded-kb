package com.zhiyuan.kb.embedding;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zhiyuan.kb.config.EmbeddingProperties;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

/**
 * DashScopeEmbeddingClient 单元测试：用 JDK 内置 HttpServer 模拟 OpenAI 兼容接口，
 * 不访问真实网络，覆盖分批、重试、鉴权头、维度校验与配置缺失。
 */
class DashScopeEmbeddingClientTest {

    private static final int DIMENSIONS = 1024;

    private final ObjectMapper objectMapper = new ObjectMapper();

    private HttpServer server;

    private String baseUrl;

    /** 处理器收到的请求数。 */
    private final AtomicInteger requestCount = new AtomicInteger();

    /** 前 N 个请求返回 500，用于验证重试。 */
    private final AtomicInteger failFirstRequests = new AtomicInteger();

    /** 非空时所有请求返回该 HTTP 状态码（如 401），用于验证不重试。 */
    private final AtomicInteger forcedStatus = new AtomicInteger();

    /** 最后一次请求的 Authorization 头。 */
    private volatile String lastAuthorization;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/embeddings", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void embedAll_splitsIntoBatchesAndKeepsOrder() {
        DashScopeEmbeddingClient client = newClient();
        List<String> texts = new ArrayList<>();
        for (int i = 0; i < 25; i++) {
            texts.add("第 " + i + " 段文本");
        }

        List<float[]> vectors = client.embedAll(texts);

        assertThat(vectors).hasSize(25);
        assertThat(vectors).allSatisfy(vector -> assertThat(vector).hasSize(DIMENSIONS));
        // batch-size=10：25 条 → 10 + 10 + 5，共 3 次请求
        assertThat(requestCount.get()).isEqualTo(3);
        assertThat(lastAuthorization).isEqualTo("Bearer test-api-key");
        // 模拟服务返回的向量第 0 维 = 批内下标 + 0.5，用于验证顺序还原
        assertThat(vectors.get(0)[0]).isEqualTo(0.5f);
        assertThat(vectors.get(10)[0]).isEqualTo(0.5f);
        assertThat(vectors.get(24)[0]).isEqualTo(4.5f);
    }

    @Test
    void request_retriesOnServerError() {
        failFirstRequests.set(1);
        DashScopeEmbeddingClient client = newClient();

        List<float[]> vectors = client.embedAll(List.of("重试测试"));

        assertThat(vectors).hasSize(1);
        assertThat(requestCount.get()).isEqualTo(2);
    }

    @Test
    void request_doesNotRetryOnUnauthorized() {
        forcedStatus.set(401);
        DashScopeEmbeddingClient client = newClient();

        assertThatThrownBy(() -> client.embedAll(List.of("鉴权失败")))
                .isInstanceOf(EmbeddingException.class)
                .hasMessageContaining("401");
        assertThat(requestCount.get()).isEqualTo(1);
    }

    @Test
    void constructor_failsFastWhenApiKeyMissing() {
        EmbeddingProperties properties = properties("   ");

        assertThatThrownBy(() -> new DashScopeEmbeddingClient(RestClient.builder(), properties, objectMapper))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DASHSCOPE_API_KEY");
    }

    // ---------------------------------------------------------------- helpers

    private DashScopeEmbeddingClient newClient() {
        return new DashScopeEmbeddingClient(RestClient.builder(), properties("test-api-key"), objectMapper);
    }

    private EmbeddingProperties properties(String apiKey) {
        EmbeddingProperties properties = new EmbeddingProperties();
        properties.setEnabled(true);
        properties.setBaseUrl(baseUrl);
        properties.setModel("text-embedding-v3");
        properties.setDimensions(DIMENSIONS);
        properties.setBatchSize(10);
        properties.setApiKey(apiKey);
        return properties;
    }

    /** 模拟 OpenAI 兼容接口：读完请求体里的 input 数量，返回同数量的 1024 维向量。 */
    private void handle(HttpExchange exchange) throws IOException {
        int current = requestCount.incrementAndGet();
        lastAuthorization = exchange.getRequestHeaders().getFirst("Authorization");

        if (forcedStatus.get() != 0) {
            respond(exchange, forcedStatus.get(), "{\"error\":{\"message\":\"forced\"}}");
            return;
        }
        if (failFirstRequests.getAndUpdate(value -> Math.max(0, value - 1)) > 0) {
            respond(exchange, 500, "{\"error\":{\"message\":\"server error\"}}");
            return;
        }

        try {
            JsonNode request = objectMapper.readTree(exchange.getRequestBody().readAllBytes());
            int count = request.path("input").size();
            int dimensions = request.path("dimensions").asInt(DIMENSIONS);
            List<Map<String, Object>> data = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                float[] vector = new float[dimensions];
                for (int d = 0; d < dimensions; d++) {
                    vector[d] = d == 0 ? i + 0.5f : 0.01f * d;
                }
                List<Float> values = new ArrayList<>(dimensions);
                for (float value : vector) {
                    values.add(value);
                }
                data.add(Map.of("object", "embedding", "index", i, "embedding", values));
            }
            String body = objectMapper.writeValueAsString(Map.of(
                    "object", "list",
                    "model", request.path("model").asText("text-embedding-v3"),
                    "data", data,
                    "usage", Map.of("prompt_tokens", 10 * count, "total_tokens", 10 * count)));
            respond(exchange, 200, body);
        } catch (RuntimeException e) {
            respond(exchange, 400, "{\"error\":{\"message\":\"bad request\"}}");
        }
        assertThat(current).isPositive();
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
