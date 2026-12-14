package com.zhiyuan.kb.chat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.config.ChatProperties;
import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientResponseException;

/**
 * DashScope（阿里云百炼）OpenAI 兼容接口的大模型客户端。
 *
 * <p>同步调用 {@code POST {base-url}/chat/completions}；流式调用同一路径并解析 SSE
 * {@code data:} 行，把 {@code choices[0].delta.content} 逐段回调给调用方。</p>
 */
@Component
@ConditionalOnProperty(prefix = "app.chat", name = "enabled", havingValue = "true", matchIfMissing = true)
public class DashScopeLlmClient implements LlmClient {

    private static final Logger log = LoggerFactory.getLogger(DashScopeLlmClient.class);

    private static final String CHAT_PATH = "/chat/completions";

    private final RestClient restClient;
    private final ChatProperties properties;
    private final ObjectMapper objectMapper;

    public DashScopeLlmClient(RestClient.Builder restClientBuilder,
                              ChatProperties properties,
                              ObjectMapper objectMapper) {
        if (!StringUtils.hasText(properties.getApiKey())) {
            throw new IllegalStateException("缺少大模型配置 app.chat.api-key（环境变量 DASHSCOPE_API_KEY）");
        }
        this.properties = properties;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(10_000);
        requestFactory.setReadTimeout(Math.max(10_000, properties.getTimeoutSeconds() * 1_000));
        this.restClient = restClientBuilder
                .baseUrl(properties.getBaseUrl())
                .defaultHeader("Authorization", "Bearer " + properties.getApiKey())
                .requestFactory(requestFactory)
                .build();
    }

    @Override
    public String complete(String systemPrompt, String userPrompt) {
        String raw;
        try {
            raw = restClient.post()
                    .uri(CHAT_PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(buildPayload(systemPrompt, userPrompt, false))
                    .retrieve()
                    .body(String.class);
        } catch (RestClientResponseException e) {
            throw new LlmException("大模型请求被拒绝（HTTP " + e.getStatusCode().value()
                    + "）：" + e.getResponseBodyAsString(), e);
        } catch (ResourceAccessException e) {
            throw new LlmException("连接大模型服务失败：" + e.getMessage(), e);
        }
        JsonNode content = readTree(raw).path("choices").path(0).path("message").path("content");
        if (!content.isTextual() || content.asText().isBlank()) {
            throw new LlmException("大模型返回内容为空");
        }
        return content.asText();
    }

    /**
     * 带工具调用的同步补全（Agent 模式用）：请求体额外携带 OpenAI 兼容的 {@code tools} 与
     * {@code tool_choice=auto}，解析 {@code choices[0].message.content} 与 {@code tool_calls}。
     *
     * <p>与 {@link #complete} 的区别：模型可能只返回工具调用而不返回文本（content 为空），
     * 因此这里不把空 content 当作错误；只有「既无文本又无工具调用」时才抛 {@link LlmException}。</p>
     */
    @Override
    public LlmToolResponse completeWithTools(String systemPrompt, List<Map<String, Object>> messages,
                                             List<Map<String, Object>> tools) {
        String raw;
        try {
            raw = restClient.post()
                    .uri(CHAT_PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(buildToolPayload(systemPrompt, messages, tools))
                    .retrieve()
                    .body(String.class);
        } catch (RestClientResponseException e) {
            throw new LlmException("大模型请求被拒绝（HTTP " + e.getStatusCode().value()
                    + "）：" + e.getResponseBodyAsString(), e);
        } catch (ResourceAccessException e) {
            throw new LlmException("连接大模型服务失败：" + e.getMessage(), e);
        }
        JsonNode message = readTree(raw).path("choices").path(0).path("message");
        JsonNode contentNode = message.path("content");
        String content = contentNode.isTextual() ? contentNode.asText() : null;
        List<LlmToolCall> toolCalls = new ArrayList<>();
        JsonNode callsNode = message.path("tool_calls");
        if (callsNode.isArray()) {
            for (JsonNode callNode : callsNode) {
                String name = callNode.path("function").path("name").asText(null);
                if (name == null || name.isBlank()) {
                    log.debug("忽略缺少 function.name 的 tool_call：{}", callNode);
                    continue;
                }
                String id = callNode.path("id").asText(null);
                if (id == null || id.isBlank()) {
                    id = "call_" + (toolCalls.size() + 1);
                }
                toolCalls.add(new LlmToolCall(id, name, readArguments(callNode.path("function").path("arguments"))));
            }
        }
        if ((content == null || content.isBlank()) && toolCalls.isEmpty()) {
            throw new LlmException("大模型返回内容为空");
        }
        return new LlmToolResponse(content, toolCalls);
    }

    @Override
    public void stream(String systemPrompt, String userPrompt, Consumer<String> onDelta) {
        try {
            restClient.post()
                    .uri(CHAT_PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(buildPayload(systemPrompt, userPrompt, true))
                    .exchange((request, response) -> {
                        if (!response.getStatusCode().is2xxSuccessful()) {
                            String body = new String(response.getBody().readAllBytes(), StandardCharsets.UTF_8);
                            throw new LlmException("大模型服务返回错误（HTTP "
                                    + response.getStatusCode().value() + "）：" + body);
                        }
                        streamDeltas(response.getBody(), onDelta);
                        return null;
                    });
        } catch (LlmException e) {
            throw e;
        } catch (RuntimeException e) {
            throw new LlmException("调用大模型流式接口失败：" + e.getMessage(), e);
        }
    }

    private void streamDeltas(InputStream body, Consumer<String> onDelta) throws IOException {
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty() || !line.startsWith("data:")) {
                    continue;
                }
                String data = line.substring("data:".length()).trim();
                if ("[DONE]".equals(data)) {
                    return;
                }
                if (data.isEmpty()) {
                    continue;
                }
                JsonNode node;
                try {
                    node = objectMapper.readTree(data);
                } catch (JsonProcessingException e) {
                    log.debug("忽略非 JSON 的流式数据：{}", data);
                    continue;
                }
                JsonNode delta = node.path("choices").path(0).path("delta").path("content");
                if (delta.isTextual() && !delta.asText().isEmpty()) {
                    onDelta.accept(delta.asText());
                }
            }
        }
    }

    private Map<String, Object> buildPayload(String systemPrompt, String userPrompt, boolean stream) {
        List<Map<String, String>> messages = List.of(
                Map.of("role", "system", "content", systemPrompt),
                Map.of("role", "user", "content", userPrompt));
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", properties.getModel());
        payload.put("messages", messages);
        payload.put("temperature", properties.getTemperature());
        payload.put("max_tokens", properties.getMaxTokens());
        payload.put("stream", stream);
        return payload;
    }

    /** 组装带工具调用的请求体：system 提示词 + 传入的上下文消息 + tools（tool_choice=auto），非流式。 */
    private Map<String, Object> buildToolPayload(String systemPrompt, List<Map<String, Object>> messages,
                                                 List<Map<String, Object>> tools) {
        List<Map<String, Object>> allMessages = new ArrayList<>();
        allMessages.add(Map.of("role", "system", "content", systemPrompt));
        if (messages != null) {
            allMessages.addAll(messages);
        }
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", properties.getModel());
        payload.put("messages", allMessages);
        payload.put("tools", tools == null ? List.of() : tools);
        payload.put("tool_choice", "auto");
        payload.put("temperature", properties.getTemperature());
        payload.put("max_tokens", properties.getMaxTokens());
        payload.put("stream", false);
        return payload;
    }

    /**
     * 读取 {@code function.arguments}：标准协议里是 JSON 字符串，这里兼容模型直接返回 JSON 对象的情况；
     * 缺失/为空时回退成 {@code "{}"}，避免下游解析拿到 null。
     */
    private String readArguments(JsonNode argumentsNode) {
        if (argumentsNode == null || argumentsNode.isMissingNode() || argumentsNode.isNull()) {
            return "{}";
        }
        if (argumentsNode.isTextual()) {
            String text = argumentsNode.asText();
            return text == null || text.isBlank() ? "{}" : text;
        }
        try {
            return objectMapper.writeValueAsString(argumentsNode);
        } catch (JsonProcessingException e) {
            throw new LlmException("大模型返回的工具参数不是合法 JSON", e);
        }
    }

    private JsonNode readTree(String raw) {
        if (raw == null || raw.isBlank()) {
            throw new LlmException("大模型服务返回空响应");
        }
        try {
            return objectMapper.readTree(raw);
        } catch (JsonProcessingException e) {
            throw new LlmException("大模型响应不是合法 JSON", e);
        }
    }
}
