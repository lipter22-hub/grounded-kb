package com.zhiyuan.kb.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * 启用 EmbeddingProperties 的绑定（真正的客户端 Bean 由 DashScopeEmbeddingClient 提供）。
 */
@Configuration
@EnableConfigurationProperties(EmbeddingProperties.class)
public class EmbeddingConfig {
}
