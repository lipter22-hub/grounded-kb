package com.zhiyuan.kb.embedding;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.config.EmbeddingProperties;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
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
 * DashScope（阿里云百炼）OpenAI 兼容接口的向量化实现。
 *
 * <p>调用 {@code POST {base-url}/embeddings}，按 batch-size 分批，429/5xx/超时自动重试，
 * 4xx（鉴权/参数错误）不重试。返回维度与配置不一致时直接失败，避免写入脏向量。</p>
 */
@Component
@ConditionalOnProperty(prefix = "app.embedding", name = "enabled", havingValue = "true", matchIfMissing = true)
public class DashScopeEmbeddingClient implements EmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(DashScopeEmbeddingClient.class);

    /** 每批最多尝试次数（含首次）。 */
    private static final int MAX_ATTEMPTS = 3;

    /** 重试基础退避：第 n 次失败后等待 n * 500ms。 */
    private static final long RETRY_BASE_DELAY_MILLIS = 500L;

    private final RestClient restClient;
    private final EmbeddingProperties properties;
    private final ObjectMapper objectMapper;

    public DashScopeEmbeddingClient(RestClient.Builder restClientBuilder,
                                    EmbeddingProperties properties,
                                    ObjectMapper objectMapper) {
        if (!StringUtils.hasText(properties.getApiKey())) {
            throw new IllegalStateException("缺少 DashScope API Key：请设置环境变量 DASHSCOPE_API_KEY");
        }
        this.properties = properties;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(10_000);
        requestFactory.setReadTimeout(60_000);
        this.restClient = restClientBuilder
                .baseUrl(properties.getBaseUrl())
                .defaultHeader("Authorization", "Bearer " + properties.getApiKey())
                .requestFactory(requestFactory)
                .build();
    }

    @Override
    public int dimensions() {
        return properties.getDimensions();
    }

    @Override
    public List<float[]> embedAll(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        int batchSize = Math.max(1, properties.getBatchSize());
        List<float[]> vectors = new ArrayList<>(texts.size());
        for (int from = 0; from < texts.size(); from += batchSize) {
            int to = Math.min(texts.size(), from + batchSize);
            vectors.addAll(requestBatch(texts.subList(from, to)));
            log.debug("embedding 批次完成 {}/{}", to, texts.size());
        }
        if (vectors.size() != texts.size()) {
            throw new EmbeddingException("embedding 返回数量与请求不一致");
        }
        return vectors;
    }

    /** 单批请求 + 重试：429/5xx/网络异常可重试，其它 4xx 直接失败。 */
    private List<float[]> requestBatch(List<String> batch) {
        RuntimeException lastFailure = null;
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                return parseResponse(doRequest(batch), batch.size());
            } catch (RestClientResponseException e) {
                int status = e.getStatusCode().value();
                if (status == 429 || status >= 500) {
                    lastFailure = new EmbeddingException("embedding 服务暂时不可用（HTTP " + status + "）", e);
                    log.warn("embedding 请求失败，准备重试 attempt={}/{}, status={}", attempt, MAX_ATTEMPTS, status);
                } else {
                    throw new EmbeddingException(
                            "embedding 请求被拒绝（HTTP " + status + "）：" + extractResponseMessage(e), e);
                }
            } catch (ResourceAccessException e) {
                lastFailure = new EmbeddingException("连接 embedding 服务失败：" + e.getMessage(), e);
                log.warn("embedding 请求超时/网络异常，准备重试 attempt={}/{}", attempt, MAX_ATTEMPTS);
            }
            sleepBeforeRetry(attempt);
        }
        throw lastFailure == null ? new EmbeddingException("调用 embedding 服务失败") : lastFailure;
    }

    private String doRequest(List<String> batch) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", properties.getModel());
        payload.put("input", batch);
        payload.put("dimensions", properties.getDimensions());
        payload.put("encoding_format", "float");
        return restClient.post()
                .uri("/embeddings")
                .contentType(MediaType.APPLICATION_JSON)
                .body(payload)
                .retrieve()
                .body(String.class);
    }

    /** 解析 OpenAI 兼容响应，按 index 还原顺序并校验数量/维度。 */
    private List<float[]> parseResponse(String raw, int expectedCount) {
        if (raw == null || raw.isBlank()) {
            throw new EmbeddingException("embedding 服务返回空响应");
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(raw);
        } catch (JsonProcessingException e) {
            throw new EmbeddingException("embedding 响应不是合法 JSON", e);
        }
        JsonNode data = root.path("data");
        if (!data.isArray() || data.size() != expectedCount) {
            throw new EmbeddingException("embedding 返回数量与请求不一致：期望 " + expectedCount
                    + "，实际 " + data.size());
        }
        float[][] vectors = new float[expectedCount][];
        for (JsonNode item : data) {
            int index = item.path("index").asInt(-1);
            JsonNode embedding = item.path("embedding");
            if (index < 0 || index >= expectedCount) {
                throw new EmbeddingException("embedding 响应 index 非法：" + index);
            }
            if (!embedding.isArray() || embedding.size() != properties.getDimensions()) {
                throw new EmbeddingException("embedding 维度不符：期望 " + properties.getDimensions()
                        + "，实际 " + (embedding.isArray() ? embedding.size() : 0));
            }
            float[] vector = new float[embedding.size()];
            for (int i = 0; i < vector.length; i++) {
                vector[i] = (float) embedding.get(i).asDouble();
            }
            vectors[index] = vector;
        }
        List<float[]> result = new ArrayList<>(expectedCount);
        for (int i = 0; i < expectedCount; i++) {
            if (vectors[i] == null) {
                throw new EmbeddingException("embedding 响应缺少 index=" + i);
            }
            result.add(vectors[i]);
        }
        return result;
    }

    private static String extractResponseMessage(RestClientResponseException e) {
        String body = e.getResponseBodyAsString();
        return body == null || body.isBlank() ? e.getStatusText() : body;
    }

    private static void sleepBeforeRetry(int attempt) {
        try {
            Thread.sleep(RETRY_BASE_DELAY_MILLIS * attempt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EmbeddingException("等待重试时被中断", e);
        }
    }
}
