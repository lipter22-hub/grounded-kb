package com.zhiyuan.kb.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 问答（生成）配置，对应 application.yml 的 app.chat 节点。
 *
 * <p>默认走阿里云百炼工作空间的 OpenAI 兼容接口；prompt 与拒答阈值都由配置驱动，
 * 方便 Day6 评测时调整策略而不改代码。</p>
 */
@ConfigurationProperties(prefix = "app.chat")
public class ChatProperties {

    /** 是否启用真实大模型调用；测试环境置 false 用桩实现。 */
    private boolean enabled = true;

    /** OpenAI 兼容接口地址（不含 /chat/completions）。 */
    private String baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";

    /** 对话模型名。 */
    private String model = "qwen3.7-flash";

    /** API Key（建议由环境变量 DASHSCOPE_API_KEY 注入，不要提交到仓库）。 */
    private String apiKey;

    /** 采样温度。 */
    private double temperature = 0.2;

    /** 单次回答最大 token 数。 */
    private int maxTokens = 1024;

    /** 单次请求超时秒数（流式接口为整体读取超时）。 */
    private int timeoutSeconds = 120;

    /** 拒答阈值：rerank 最高分低于该值时直接拒答，不调用大模型。 */
    private double minScore = 0.2;

    /** 拒答阈值（rerank 不可用时的降级口径）：向量余弦相似度低于该值时直接拒答。 */
    private double minVectorScore = 0.2;

    /** 默认引用条数。 */
    private int topK = 5;

    /** 每路召回的候选数量。 */
    private int retrievalCandidates = 20;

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

    public double getTemperature() {
        return temperature;
    }

    public void setTemperature(double temperature) {
        this.temperature = temperature;
    }

    public int getMaxTokens() {
        return maxTokens;
    }

    public void setMaxTokens(int maxTokens) {
        this.maxTokens = maxTokens;
    }

    public int getTimeoutSeconds() {
        return timeoutSeconds;
    }

    public void setTimeoutSeconds(int timeoutSeconds) {
        this.timeoutSeconds = timeoutSeconds;
    }

    public double getMinScore() {
        return minScore;
    }

    public void setMinScore(double minScore) {
        this.minScore = minScore;
    }

    public double getMinVectorScore() {
        return minVectorScore;
    }

    public void setMinVectorScore(double minVectorScore) {
        this.minVectorScore = minVectorScore;
    }

    public int getTopK() {
        return topK;
    }

    public void setTopK(int topK) {
        this.topK = topK;
    }

    public int getRetrievalCandidates() {
        return retrievalCandidates;
    }

    public void setRetrievalCandidates(int retrievalCandidates) {
        this.retrievalCandidates = retrievalCandidates;
    }
}
