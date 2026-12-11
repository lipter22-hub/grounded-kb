package com.zhiyuan.kb.config;

import com.aliyun.oss.OSS;
import com.aliyun.oss.OSSClientBuilder;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.util.StringUtils;

/**
 * 阿里云 OSS 装配：启动时校验必填配置并创建线程安全的 OSSClient（单例）。
 */
@Configuration
@EnableConfigurationProperties(OssProperties.class)
public class OssConfig {

    @Bean(destroyMethod = "shutdown")
    @ConditionalOnProperty(prefix = "app.oss", name = "enabled", havingValue = "true", matchIfMissing = true)
    public OSS ossClient(OssProperties properties) {
        requireNotBlank(properties.getEndpoint(), "app.oss.endpoint");
        requireNotBlank(properties.getBucket(), "app.oss.bucket");
        requireNotBlank(properties.getAccessKeyId(),
                "app.oss.access-key-id（环境变量 ALIYUN_OSS_ACCESS_KEY_ID）");
        requireNotBlank(properties.getAccessKeySecret(),
                "app.oss.access-key-secret（环境变量 ALIYUN_OSS_ACCESS_KEY_SECRET）");
        return new OSSClientBuilder().build(
                properties.getEndpoint(),
                properties.getAccessKeyId(),
                properties.getAccessKeySecret());
    }

    private static void requireNotBlank(String value, String name) {
        if (!StringUtils.hasText(value)) {
            throw new IllegalStateException("缺少 OSS 配置 " + name + "，请检查环境变量或 application.yml");
        }
    }
}
