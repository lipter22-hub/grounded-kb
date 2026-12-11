package com.zhiyuan.kb.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Embedding 配置，对应 application.yml 的 app.embedding 节点。
 *
 * <p>默认走阿里云百炼 DashScope 的 OpenAI 兼容接口；换其它 OpenAI 兼容服务
 * （如硅基流动 bge-m3）只需改 base-url / model / dimensions，无需改代码。</p>
 */
@ConfigurationProperties(prefix = "app.embedding")
public class EmbeddingProperties {

    /** 是否启用真实 embedding 调用；测试环境置 false 用桩实现。 */
    private boolean enabled = true;

    /** OpenAI 兼容接口地址（不含 /embeddings）。 */
    private String baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";

    /** 向量模型名（与 application.yml 保持一致，避免代码默认值与文档悄悄分叉）。 */
    private String model = "qwen3.7-text-embedding";

    /** 向量维度，必须与 document_chunk.embedding 列的 vector(1024) 一致。 */
    private int dimensions = 1024;

    /** 单次请求最多文本条数（DashScope 向量接口单次上限 10）。 */
    private int batchSize = 10;

    /** API Key（建议由环境变量 DASHSCOPE_API_KEY 注入，不要提交到仓库）。 */
    private String apiKey;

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

    public int getDimensions() {
        return dimensions;
    }

    public void setDimensions(int dimensions) {
        this.dimensions = dimensions;
    }

    public int getBatchSize() {
        return batchSize;
    }

    public void setBatchSize(int batchSize) {
        this.batchSize = batchSize;
    }

    public String getApiKey() {
        return apiKey;
    }

    public void setApiKey(String apiKey) {
        this.apiKey = apiKey;
    }
}
