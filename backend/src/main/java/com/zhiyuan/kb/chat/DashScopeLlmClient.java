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
