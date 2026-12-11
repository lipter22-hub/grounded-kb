package com.zhiyuan.kb.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * AI 相关配置装配：Rerank 与问答的配置属性。
 *
 * <p>Embedding 的配置仍由 {@code EmbeddingConfig} 单独开启，保持各层配置独立。</p>
 */
@Configuration
@EnableConfigurationProperties({RerankProperties.class, ChatProperties.class})
public class AiConfig {
}
