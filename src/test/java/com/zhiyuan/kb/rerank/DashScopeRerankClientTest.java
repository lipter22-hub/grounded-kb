package com.zhiyuan.kb.rerank;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zhiyuan.kb.config.RerankProperties;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.web.client.RestClient;

/**
 * DashScopeRerankClient 单元测试：用 JDK 内置 HttpServer 模拟文本排序接口，不访问真实网络。
 */
class DashScopeRerankClientTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private HttpServer server;
    private String baseUrl;

    private final AtomicInteger requestCount = new AtomicInteger();
    private final AtomicInteger forcedStatus = new AtomicInteger();
    private volatile String responseBody = "{}";
    private volatile String lastAuthorization;
    private volatile String lastBody;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(DashScopeRerankClient.RERANK_PATH, this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void rerank_sortsByScoreDescAndLimitsTopN() {
        responseBody = "{\"output\":{\"results\":["
                + "{\"index\":0,\"relevance_score\":0.1},"
                + "{\"index\":1,\"relevance_score\":0.9},"
                + "{\"index\":2,\"relevance_score\":0.5}]}}";

        List<RerankHit> hits = newClient().rerank("问题", List.of("文档A", "文档B", "文档C"), 2);

        assertThat(hits).hasSize(2);
        assertThat(hits.get(0).index()).isEqualTo(1);
        assertThat(hits.get(0).score()).isEqualTo(0.9);
        assertThat(hits.get(1).index()).isEqualTo(2);
        assertThat(lastAuthorization).isEqualTo("Bearer test-api-key");
        assertThat(lastBody).contains("\"top_n\":2", "\"return_documents\":false", "问题");
    }

    @Test
    void rerank_parsesRootLevelResultsAndScoreField() {
        responseBody = "{\"results\":[{\"index\":0,\"score\":0.7}]}";

        List<RerankHit> hits = newClient().rerank("问题", List.of("文档A"), 1);

        assertThat(hits).hasSize(1);
        assertThat(hits.get(0).index()).isZero();
        assertThat(hits.get(0).score()).isEqualTo(0.7);
    }

    @Test
    void rerank_httpError_throwsRerankException() {
        forcedStatus.set(500);

        assertThatThrownBy(() -> newClient().rerank("问题", List.of("文档A"), 1))
                .isInstanceOf(RerankException.class)
                .hasMessageContaining("500");
        assertThat(requestCount.get()).isEqualTo(1);
    }

    @Test
    void rerank_emptyDocuments_returnsEmptyWithoutRequest() {
        assertThat(newClient().rerank("问题", List.of(), 5)).isEmpty();
        assertThat(requestCount.get()).isZero();
    }

    @Test
    void constructor_failsFastWhenApiKeyMissing() {
        assertThatThrownBy(() -> new DashScopeRerankClient(
                RestClient.builder(), properties("  "), objectMapper))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DASHSCOPE_API_KEY");
    }

    private DashScopeRerankClient newClient() {
        return new DashScopeRerankClient(RestClient.builder(), properties("test-api-key"), objectMapper);
    }

    private RerankProperties properties(String apiKey) {
        RerankProperties properties = new RerankProperties();
        properties.setEnabled(true);
        properties.setBaseUrl(baseUrl);
        properties.setModel("qwen3.7-text-rerank");
        properties.setApiKey(apiKey);
        properties.setTimeoutSeconds(10);
        properties.setTopN(5);
        return properties;
    }

    private void handle(HttpExchange exchange) throws IOException {
        requestCount.incrementAndGet();
        lastAuthorization = exchange.getRequestHeaders().getFirst("Authorization");
        lastBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        int status = forcedStatus.get() == 0 ? 200 : forcedStatus.get();
        String body = status == 200 ? responseBody : "{\"error\":{\"message\":\"forced\"}}";
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
