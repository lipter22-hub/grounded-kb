package com.zhiyuan.kb.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 阿里云 OSS 配置，对应 application.yml 的 app.oss 节点。
 */
@ConfigurationProperties(prefix = "app.oss")
public class OssProperties {

    /** 是否启用 OSS 存储；测试环境置 false 以复用内存实现。 */
    private boolean enabled = true;

    /** OSS 访问域名，如 https://oss-cn-beijing.aliyuncs.com。 */
    private String endpoint;

    /** Bucket 名称。 */
    private String bucket;

    /** RAM 用户 AccessKeyId（建议通过环境变量注入）。 */
    private String accessKeyId;

    /** RAM 用户 AccessKeySecret（建议通过环境变量注入）。 */
    private String accessKeySecret;

    /** 对象 key 前缀，默认 documents/。 */
    private String keyPrefix = "documents/";

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public String getEndpoint() {
        return endpoint;
    }

    public void setEndpoint(String endpoint) {
        this.endpoint = endpoint;
    }

    public String getBucket() {
        return bucket;
    }

    public void setBucket(String bucket) {
        this.bucket = bucket;
    }

    public String getAccessKeyId() {
        return accessKeyId;
    }

    public void setAccessKeyId(String accessKeyId) {
        this.accessKeyId = accessKeyId;
    }

    public String getAccessKeySecret() {
        return accessKeySecret;
    }

    public void setAccessKeySecret(String accessKeySecret) {
        this.accessKeySecret = accessKeySecret;
    }

    public String getKeyPrefix() {
        return keyPrefix;
    }

    public void setKeyPrefix(String keyPrefix) {
        this.keyPrefix = keyPrefix;
    }
}
