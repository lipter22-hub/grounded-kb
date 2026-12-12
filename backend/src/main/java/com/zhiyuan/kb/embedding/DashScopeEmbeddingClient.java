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
 * 文本向量化客户端：调用 DashScope（阿里云百炼）的 OpenAI 兼容接口，把文字变成向量。
 *
 * <p><b>它是什么：</b>把一段文字算成 1024 个浮点数（向量）。语义越接近的两段文字，向量越相似；
 * 存进 PostgreSQL 的 pgvector 字段后，就能用「余弦距离」做语义检索。</p>
 *
 * <p><b>谁调用它：</b>{@code DocumentProcessingService}（把每个切块向量化写入数据库）和
 * {@code RetrievalService}（把用户问题向量化、用于检索）。业务代码只依赖 {@link EmbeddingClient}
 * 接口，所以测试时能把这一层替换成「桩实现」，不联网、不花钱。</p>
 *
 * <p><b>一次真实网络请求长这样：</b>
 * <pre>
 * POST {base-url}/embeddings          // base-url 类似 https://ws-xxx/compatible-mode/v1
 * Authorization: Bearer sk-xxx        // 构造器里统一加好的鉴权头
 * Content-Type: application/json
 * {"model":"qwen3.7-text-embedding","input":["第一段","第二段"],"dimensions":1024,"encoding_format":"float"}
 *
 * 200 OK
 * {"data":[{"index":0,"embedding":[0.013,-0.002, ...共 1024 个]},
 *          {"index":1,"embedding":[...]}],
 *  "usage":{"total_tokens":8}}
 * </pre>
 *
 * <p><b>失败策略：</b>429（限流）/ 5xx（服务端故障）/ 网络超时 → 指数退避后重试，最多 3 次；
 * 401（Key 错）、400（参数错）等 4xx → 重试也没用，直接失败；
 * 返回的数量或维度对不上 → 直接失败，绝不把脏向量写进数据库。</p>
 */
@Component
@ConditionalOnProperty(prefix = "app.embedding", name = "enabled", havingValue = "true", matchIfMissing = true)
public class DashScopeEmbeddingClient implements EmbeddingClient {

    private static final Logger log = LoggerFactory.getLogger(DashScopeEmbeddingClient.class);

    /** 每批最多尝试次数（1 次首次 + 2 次重试）。 */
    private static final int MAX_ATTEMPTS = 3;

    /** 重试基础退避时间：第 n 次失败后等待 n * 500ms（第 1 次失败等 500ms，第 2 次等 1000ms）。 */
    private static final long RETRY_BASE_DELAY_MILLIS = 500L;

    /** Spring 提供的 HTTP 客户端，已经带好 base-url 和 Authorization 头。 */
    private final RestClient restClient;

    /** 向量化相关配置：网关地址、模型名、Key、维度、批大小。 */
    private final EmbeddingProperties properties;

    /** 用来把响应 JSON 字符串解析成树，方便按字段取数据。 */
    private final ObjectMapper objectMapper;

    /**
     * 构造器：创建客户端时做三件事 —— 校验 Key、记录配置、构建带鉴权头的 HTTP 客户端。
     *
     * <p>注意这里是「启动即校验」：没有 Key 时应用启动就失败（fail-fast），
     * 而不是等到第一次调用才报错，能尽早暴露环境变量没配的问题。</p>
     */
    public DashScopeEmbeddingClient(RestClient.Builder restClientBuilder,
                                    EmbeddingProperties properties,
                                    ObjectMapper objectMapper) {
        // ① 没有 API Key 直接抛异常：错误信息写清楚要配哪个环境变量，方便排查
        if (!StringUtils.hasText(properties.getApiKey())) {
            throw new IllegalStateException("缺少 DashScope API Key：请设置环境变量 DASHSCOPE_API_KEY");
        }
        this.properties = properties;
        this.objectMapper = objectMapper;

        // ② 设置超时：连接 10 秒（连不上网关别一直等），读取 60 秒（批量向量化可能较慢）
        SimpleClientHttpRequestFactory requestFactory = new SimpleClientHttpRequestFactory();
        requestFactory.setConnectTimeout(10_000);
        requestFactory.setReadTimeout(60_000);

        // ③ 构建 RestClient：
        //    baseUrl        —— 网关地址，来自配置，例如 .../compatible-mode/v1
        //    defaultHeader  —— 统一加鉴权头，之后每次请求不用再手写 Key
        //    requestFactory —— 上面设置好的超时策略
        this.restClient = restClientBuilder
                .baseUrl(properties.getBaseUrl())
                .defaultHeader("Authorization", "Bearer " + properties.getApiKey())
                .requestFactory(requestFactory)
                .build();
    }

    /** 返回配置的向量维度（本项目 1024），写库前和建检索 SQL 时都会用到。 */
    @Override
    public int dimensions() {
        return properties.getDimensions();
    }

    /**
     * 把一批文本全部向量化，返回结果顺序与入参文本一一对应。
     *
     * <p>为什么要分批：一次传太多文本，请求体大、耗时长、失败重试成本也高；
     * 按 {@code batch-size}（默认 10 条）切开发，失败时只重试那一小批。</p>
     *
     * @param texts 待向量化的文本列表
     * @return 与 texts 等长的向量列表（每条是 1024 个 float）
     */
    @Override
    public List<float[]> embedAll(List<String> texts) {
        // ① 空输入直接返回，不必浪费一次网络请求
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        int batchSize = Math.max(1, properties.getBatchSize());
        List<float[]> vectors = new ArrayList<>(texts.size());

        // ② 按 batch-size 切分：from 是本批起点，to 是本批终点（左闭右开）
        for (int from = 0; from < texts.size(); from += batchSize) {
            int to = Math.min(texts.size(), from + batchSize);
            // ③ 每一小批单独请求 + 重试，成功后把结果追加到总列表
            vectors.addAll(requestBatch(texts.subList(from, to)));
            log.debug("embedding 批次完成 {}/{}", to, texts.size());
        }

        // ④ 防御性校验：所有批次加起来必须和输入条数一致，否则说明有数据丢了
        if (vectors.size() != texts.size()) {
            throw new EmbeddingException("embedding 返回数量与请求不一致");
        }
        return vectors;
    }

    /**
     * 对「一小批」文本发起请求，并处理重试逻辑。
     *
     * <p>失败分两类：
     * <ul>
     *   <li>429（限流）、5xx（服务端故障）、网络超时 → 可重试，等一会儿再来；</li>
     *   <li>其它 4xx（401 Key 错、400 参数错）→ 重试也不会成功，立即失败并带上服务端错误信息。</li>
     * </ul>
     *
     * @param batch 这一批要向量化的文本
     * @return 这一批对应的向量
     */
    private List<float[]> requestBatch(List<String> batch) {
        RuntimeException lastFailure = null;
        // 最多尝试 MAX_ATTEMPTS 次（含首次）
        for (int attempt = 1; attempt <= MAX_ATTEMPTS; attempt++) {
            try {
                // 成功路径：发请求 → 解析响应 → 返回
                return parseResponse(doRequest(batch), batch.size());
            } catch (RestClientResponseException e) {
                // 服务端返回了「非 2xx」状态码
                int status = e.getStatusCode().value();
                if (status == 429 || status >= 500) {
                    // 限流或服务端临时故障：记录下来，等一会儿重试
                    lastFailure = new EmbeddingException("embedding 服务暂时不可用（HTTP " + status + "）", e);
                    log.warn("embedding 请求失败，准备重试 attempt={}/{}, status={}", attempt, MAX_ATTEMPTS, status);
                } else {
                    // 鉴权/参数类错误：重试也没有意义，立即抛出
                    throw new EmbeddingException(
                            "embedding 请求被拒绝（HTTP " + status + "）：" + extractResponseMessage(e), e);
                }
            } catch (ResourceAccessException e) {
                // 网络层异常：连不上、读超时等，属于可重试情况
                lastFailure = new EmbeddingException("连接 embedding 服务失败：" + e.getMessage(), e);
                log.warn("embedding 请求超时/网络异常，准备重试 attempt={}/{}", attempt, MAX_ATTEMPTS);
            }
            // 本次失败 → 按重试次数线性递增等待时间，避免把服务端打得更瘸
            sleepBeforeRetry(attempt);
        }
        // 重试用完仍然失败：抛出最后一次的异常
        throw lastFailure == null ? new EmbeddingException("调用 embedding 服务失败") : lastFailure;
    }

    /**
     * 真正发出一次 HTTP 请求，返回原始响应字符串（解析交给 parseResponse）。
     *
     * <p>请求体按 OpenAI 兼容格式组装：
     * <ul>
     *   <li>{@code model}：用哪个向量模型；</li>
     *   <li>{@code input}：这批判文本；</li>
     *   <li>{@code dimensions}：要多少维（本项目 1024）；</li>
     *   <li>{@code encoding_format}：返回 float 数组（而不是 base64 编码）。</li>
     * </ul>
     */
    private String doRequest(List<String> batch) {
        // 用 LinkedHashMap 保证字段顺序稳定（方便抓日志/测试断言）
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", properties.getModel());
        payload.put("input", batch);
        payload.put("dimensions", properties.getDimensions());
        payload.put("encoding_format", "float");

        // POST {base-url}/embeddings，body 以 JSON 发送，响应先按字符串接收
        return restClient.post()
                .uri("/embeddings")
                .contentType(MediaType.APPLICATION_JSON)
                .body(payload)
                .retrieve()
                .body(String.class);
    }

    /**
     * 解析响应，并把「乱序返回」的向量按 index 放回正确位置。
     *
     * <p>服务端返回格式：{@code {"data":[{"index":0,"embedding":[...]}, ...]}}。
     * 这里做四层校验，任何一层不通过都直接失败：
     * ① data 数组长度等于请求条数；② index 合法；③ 每个向量维度等于配置维度；
     * ④ 每个位置都有值（防止服务端少返回留下 null）。</p>
     */
    private List<float[]> parseResponse(String raw, int expectedCount) {
        // ① 空响应直接失败
        if (raw == null || raw.isBlank()) {
            throw new EmbeddingException("embedding 服务返回空响应");
        }

        // ② 解析 JSON；格式不对也直接失败
        JsonNode root;
        try {
            root = objectMapper.readTree(raw);
        } catch (JsonProcessingException e) {
            throw new EmbeddingException("embedding 响应不是合法 JSON", e);
        }

        // ③ 校验返回的条数
        JsonNode data = root.path("data");
        if (!data.isArray() || data.size() != expectedCount) {
            throw new EmbeddingException("embedding 返回数量与请求不一致：期望 " + expectedCount
                    + "，实际 " + data.size());
        }

        // ④ 用 index 作为下标放进数组，保证「返回顺序」与「输入顺序」一致
        float[][] vectors = new float[expectedCount][];
        for (JsonNode item : data) {
            int index = item.path("index").asInt(-1);
            JsonNode embedding = item.path("embedding");

            // index 越界说明响应异常，直接失败
            if (index < 0 || index >= expectedCount) {
                throw new EmbeddingException("embedding 响应 index 非法：" + index);
            }
            // 维度必须和配置一致（比如 1024）；不一致写库后检索会直接错
            if (!embedding.isArray() || embedding.size() != properties.getDimensions()) {
                throw new EmbeddingException("embedding 维度不符：期望 " + properties.getDimensions()
                        + "，实际 " + (embedding.isArray() ? embedding.size() : 0));
            }

            // JSON 数字 → float 数组
            float[] vector = new float[embedding.size()];
            for (int i = 0; i < vector.length; i++) {
                vector[i] = (float) embedding.get(i).asDouble();
            }
            vectors[index] = vector;
        }

        // ⑤ 检查是否有位置没被填（服务端少返回某条时会留下 null）
        List<float[]> result = new ArrayList<>(expectedCount);
        for (int i = 0; i < expectedCount; i++) {
            if (vectors[i] == null) {
                throw new EmbeddingException("embedding 响应缺少 index=" + i);
            }
            result.add(vectors[i]);
        }
        return result;
    }

    /** 从非 2xx 响应中提取一段可读的错误信息（没有响应体就用状态文本）。 */
    private static String extractResponseMessage(RestClientResponseException e) {
        String body = e.getResponseBodyAsString();
        return body == null || body.isBlank() ? e.getStatusText() : body;
    }

    /** 重试前等待：attempt 越大等得越久；等待期间线程被中断则恢复中断标记并失败。 */
    private static void sleepBeforeRetry(int attempt) {
        try {
            Thread.sleep(RETRY_BASE_DELAY_MILLIS * attempt);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new EmbeddingException("等待重试时被中断", e);
        }
    }
}
