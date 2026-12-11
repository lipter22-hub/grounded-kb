package com.zhiyuan.kb.rerank;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhiyuan.kb.config.RerankProperties;
import java.util.ArrayList;
import java.util.Comparator;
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
 * DashScope 文本排序（Rerank）实现。
 *
 * <p>请求：{@code POST {base-url}/api/v1/services/rerank/text-rerank/text-rerank}，body 为
 * {@code {"model": "...", "input": {"query": "...", "documents": [...]}, "parameters": {"top_n": N}}}；
 * 响应：{@code {"output": {"results": [{"index": 0, "relevance_score": 0.52}, ...]}}}。
 * 兼容根节点直接返回 results 的格式，字段也兼容 score。</p>
 */
@Component
@ConditionalOnProperty(prefix = "app.rerank", name = "enabled", havingValue = "true", matchIfMissing = true)
public class DashScopeRerankClient implements RerankClient {

    private static final Logger log = LoggerFactory.getLogger(DashScopeRerankClient.class);

    /** DashScope 文本排序接口路径。 */
    static final String RERANK_PATH = "/api/v1/services/rerank/text-rerank/text-rerank";

    private final RestClient restClient;
    private final RerankProperties properties;
    private final ObjectMapper objectMapper;

    public DashScopeRerankClient(RestClient.Builder restClientBuilder,
                                 RerankProperties properties,
                                 ObjectMapper objectMapper) {
        if (!StringUtils.hasText(properties.getApiKey())) {
            throw new IllegalStateException("缺少 Rerank 配置 app.rerank.api-key（环境变量 DASHSCOPE_API_KEY）");
        }
        this.properties = properties;
        this.objectMapper = objectMapper;
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(5_000);
        requestFactory.setReadTimeout(Math.max(1_000, properties.getTimeoutSeconds() * 1_000));
        this.restClient = restClientBuilder
                .baseUrl(properties.getBaseUrl())
                .defaultHeader("Authorization", "Bearer " + properties.getApiKey())
                .requestFactory(requestFactory)
                .build();
    }

    @Override
    public List<RerankHit> rerank(String query, List<String> documents, int topN) {
        if (documents == null || documents.isEmpty() || topN <= 0) {
            return List.of();
        }
        String raw;
        try {
            raw = restClient.post()
                    .uri(RERANK_PATH)
                    .contentType(MediaType.APPLICATION_JSON)
                    .body(buildPayload(query, documents, topN))
                    .retrieve()
                    .body(String.class);
        } catch (RestClientResponseException e) {
            throw new RerankException("Rerank 请求被拒绝（HTTP " + e.getStatusCode().value()
                    + "）：" + e.getResponseBodyAsString(), e);
        } catch (ResourceAccessException e) {
            throw new RerankException("连接 Rerank 服务失败：" + e.getMessage(), e);
        }
        return parseResponse(raw, documents.size(), topN);
    }

    private Map<String, Object> buildPayload(String query, List<String> documents, int topN) {
        Map<String, Object> input = new LinkedHashMap<>();
        input.put("query", query == null ? "" : query);
        input.put("documents", documents);
        Map<String, Object> parameters = new LinkedHashMap<>();
        parameters.put("top_n", Math.min(topN, documents.size()));
        parameters.put("return_documents", false);
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", properties.getModel());
        payload.put("input", input);
        payload.put("parameters", parameters);
        return payload;
    }

    private List<RerankHit> parseResponse(String raw, int documentCount, int topN) {
        if (raw == null || raw.isBlank()) {
            throw new RerankException("Rerank 服务返回空响应");
        }
        JsonNode root;
        try {
            root = objectMapper.readTree(raw);
        } catch (JsonProcessingException e) {
            throw new RerankException("Rerank 响应不是合法 JSON", e);
        }
        JsonNode results = root.path("output").path("results");
        if (!results.isArray()) {
            results = root.path("results");
        }
        if (!results.isArray()) {
            throw new RerankException("Rerank 响应缺少 results 字段");
        }
        List<RerankHit> hits = new ArrayList<>(results.size());
        for (JsonNode item : results) {
            int index = item.path("index").asInt(-1);
            if (index < 0 || index >= documentCount) {
                log.debug("忽略越界的 rerank 下标 index={}", index);
                continue;
            }
            double score = item.has("relevance_score")
                    ? item.path("relevance_score").asDouble()
                    : item.path("score").asDouble();
            hits.add(new RerankHit(index, score));
        }
        hits.sort(Comparator.comparingDouble(RerankHit::score).reversed());
        if (hits.size() > topN) {
            hits = new ArrayList<>(hits.subList(0, topN));
        }
        log.info("Rerank 完成 candidates={} hits={} topScore={}",
                documentCount, hits.size(), hits.isEmpty() ? "NA" : hits.get(0).score());
        return List.copyOf(hits);
    }
}
