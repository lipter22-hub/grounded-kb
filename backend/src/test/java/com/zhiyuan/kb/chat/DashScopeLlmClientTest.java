package com.zhiyuan.kb.chat;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.zhiyuan.kb.config.ChatProperties;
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
 * DashScopeLlmClient 单元测试：用 JDK 内置 HttpServer 模拟 OpenAI 兼容接口，
 * 覆盖同步补全、SSE 流式解析与错误处理，不访问真实网络。
 */
class DashScopeLlmClientTest {

    private final ObjectMapper objectMapper = new ObjectMapper();

    private HttpServer server;
    private String baseUrl;

    private final AtomicInteger requestCount = new AtomicInteger();
    private final AtomicInteger forcedStatus = new AtomicInteger();
    private volatile String lastBody;
    private volatile String toolResponse = """
            {"choices":[{"message":{"content":null,"tool_calls":[{"id":"call_1","type":"function","function":{"name":"knowledge_search","arguments":"{\\"query\\":\\"Recall@5\\"}"}}]}}]}
            """;

    @BeforeEach
    void startServer() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat/completions", this::handle);
        server.start();
        baseUrl = "http://127.0.0.1:" + server.getAddress().getPort();
    }

    @AfterEach
    void stopServer() {
        server.stop(0);
    }

    @Test
    void complete_parsesAnswer() {
        String answer = newClient().complete("系统提示", "用户问题");

        assertThat(answer).isEqualTo("你好[1]");
        assertThat(lastBody).contains("\"stream\":false", "\"model\":\"qwen3.7-flash\"");
    }

    @Test
    void complete_httpError_throwsLlmException() {
        forcedStatus.set(500);

        assertThatThrownBy(() -> newClient().complete("系统提示", "用户问题"))
                .isInstanceOf(LlmException.class)
                .hasMessageContaining("500");
        assertThat(requestCount.get()).isEqualTo(1);
    }

    @Test
    void stream_collectsDeltasInOrder() {
        List<String> deltas = new ArrayList<>();

        newClient().stream("系统提示", "用户问题", deltas::add);

        assertThat(deltas).containsExactly("你", "好");
        assertThat(lastBody).contains("\"stream\":true");
    }

    // ---------------------------------------------------------------- Agent 工具调用（非流式 completeWithTools）

    @Test
    void completeWithTools_parsesToolCallsAndSendsOpenAiCompatiblePayload() {
        List<Map<String, Object>> messages = List.of(
                Map.of("role", "user", "content", "Recall@5 怎么计算"),
                Map.of("role", "assistant", "content", "先查一下知识库"));
        List<Map<String, Object>> tools = List.of(Map.of(
                "type", "function",
                "function", Map.of(
                        "name", "knowledge_search",
                        "description", "检索知识库",
                        "parameters", Map.of("type", "object", "properties", Map.of()))));

        LlmToolResponse response = newClient().completeWithTools("系统提示", messages, tools);

        assertThat(response.content()).isNull();
        assertThat(response.hasToolCalls()).isTrue();
        assertThat(response.toolCalls()).hasSize(1);
        LlmToolCall call = response.toolCalls().get(0);
        assertThat(call.id()).isEqualTo("call_1");
        assertThat(call.name()).isEqualTo("knowledge_search");
        assertThat(call.arguments()).isEqualTo("{\"query\":\"Recall@5\"}");
        // 请求体：model / system+上下文 messages / tools / tool_choice=auto / temperature / max_tokens / 非流式
        assertThat(lastBody).contains(
                "\"model\":\"qwen3.7-flash\"",
                "\"tool_choice\":\"auto\"",
                "\"tools\":[",
                "\"stream\":false",
                "\"temperature\":0.2",
                "\"max_tokens\":128",
                "\"role\":\"system\"",
                "\"content\":\"系统提示\"",
                "\"role\":\"user\"",
                "\"content\":\"Recall@5 怎么计算\"",
                "\"role\":\"assistant\"",
                "\"content\":\"先查一下知识库\"");
    }

    @Test
    void completeWithTools_parsesFinalContentWithoutToolCalls() {
        toolResponse = "{\"choices\":[{\"message\":{\"content\":\"最终答案[1]\"}}]}";

        LlmToolResponse response = newClient().completeWithTools("系统提示",
                List.of(Map.of("role", "user", "content", "问题")), List.of());

        assertThat(response.content()).isEqualTo("最终答案[1]");
        assertThat(response.hasToolCalls()).isFalse();
        assertThat(response.toolCalls()).isEmpty();
        assertThat(lastBody).contains("\"tool_choice\":\"auto\"", "\"tools\":[]");
    }

    @Test
    void completeWithTools_toolCallMissingIdAndArguments_fallsBackToDefaults() {
        toolResponse = "{\"choices\":[{\"message\":{\"content\":null,\"tool_calls\":"
                + "[{\"type\":\"function\",\"function\":{\"name\":\"current_time\"}}]}}]}";

        LlmToolResponse response = newClient().completeWithTools("系统提示",
                List.of(Map.of("role", "user", "content", "现在几点")), List.of());

        assertThat(response.hasToolCalls()).isTrue();
        LlmToolCall call = response.toolCalls().get(0);
        assertThat(call.id()).isEqualTo("call_1");
        assertThat(call.name()).isEqualTo("current_time");
        assertThat(call.arguments()).isEqualTo("{}");
    }

    @Test
    void completeWithTools_httpError_throwsLlmException() {
        forcedStatus.set(500);

        assertThatThrownBy(() -> newClient().completeWithTools("系统提示",
                List.of(Map.of("role", "user", "content", "问题")), List.of()))
                .isInstanceOf(LlmException.class)
                .hasMessageContaining("500");
        assertThat(requestCount.get()).isEqualTo(1);
    }

    @Test
    void completeWithTools_emptyContentAndNoToolCalls_throwsLlmException() {
        toolResponse = "{\"choices\":[{\"message\":{\"content\":\"\"}}]}";

        assertThatThrownBy(() -> newClient().completeWithTools("系统提示",
                List.of(Map.of("role", "user", "content", "问题")), List.of()))
                .isInstanceOf(LlmException.class)
                .hasMessageContaining("为空");
    }

    @Test
    void constructor_failsFastWhenApiKeyMissing() {
        assertThatThrownBy(() -> new DashScopeLlmClient(
                RestClient.builder(), properties("  "), objectMapper))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("DASHSCOPE_API_KEY");
    }

    private DashScopeLlmClient newClient() {
        return new DashScopeLlmClient(RestClient.builder(), properties("test-api-key"), objectMapper);
    }

    private ChatProperties properties(String apiKey) {
        ChatProperties properties = new ChatProperties();
        properties.setEnabled(true);
        properties.setBaseUrl(baseUrl);
        properties.setModel("qwen3.7-flash");
        properties.setApiKey(apiKey);
        properties.setTemperature(0.2);
        properties.setMaxTokens(128);
        properties.setTimeoutSeconds(10);
        return properties;
    }

    private void handle(HttpExchange exchange) throws IOException {
        requestCount.incrementAndGet();
        lastBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
        if (forcedStatus.get() != 0) {
            respond(exchange, forcedStatus.get(), "application/json",
                    "{\"error\":{\"message\":\"forced\"}}");
            return;
        }
        if (lastBody.contains("\"stream\":true")) {
            String sse = "data: {\"choices\":[{\"delta\":{\"content\":\"你\"}}]}\n\n"
                    + "data: {\"choices\":[{\"delta\":{\"content\":\"好\"}}]}\n\n"
                    + "data: [DONE]\n\n";
            respond(exchange, 200, "text/event-stream", sse);
            return;
        }
        if (lastBody.contains("\"tool_choice\":\"auto\"")) {
            respond(exchange, 200, "application/json", toolResponse);
            return;
        }
        respond(exchange, 200, "application/json",
                "{\"choices\":[{\"message\":{\"content\":\"你好[1]\"}}]}");
    }

    private static void respond(HttpExchange exchange, int status, String contentType, String body)
            throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().set("Content-Type", contentType);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
        exchange.close();
    }
}
