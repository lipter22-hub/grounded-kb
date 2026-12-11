package com.zhiyuan.kb.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Rerank（文本排序）配置，对应 application.yml 的 app.rerank 节点。
 *
 * <p>默认走阿里云百炼 DashScope 的文本排序服务；base-url 是工作空间根地址，
 * 具体接口路径在 {@code DashScopeRerankClient} 中拼接。</p>
 */
@ConfigurationProperties(prefix = "app.rerank")
public class RerankProperties {

    /** 是否启用真实 rerank 调用；关闭或调用失败时降级为 RRF 顺序。 */
    private boolean enabled = true;

    /** DashScope 服务根地址（不含 /api/v1/... 路径）。 */
    private String baseUrl = "https://dashscope.aliyuncs.com";

    /** 排序模型名。 */
    private String model = "qwen3.7-text-rerank";

    /** API Key（建议由环境变量 DASHSCOPE_API_KEY 注入，不要提交到仓库）。 */
    private String apiKey;

    /** 默认保留条数（调用方未指定时使用）。 */
    private int topN = 5;

    /** 单次调用超时秒数。 */
    private int timeoutSeconds = 30;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getBaseUrl() {
        return baseUrl;
    }

    public void setBaseUrl(String baseUrl) {
        this.baseUrl = baseUrl;
    }

    public String getModel() {
        return model;
    }

    public void setModel(String model) {
        this.model = model;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }

    public int getTopN() {
        return topN;
    }

    public void setTopN(int topN) {
        this.topN = topN;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(int timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }
}
