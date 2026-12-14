package com.zhiyuan.kb.cache;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

/**
 * 缓存装配：
 * <ul>
 *   <li>{@code app.redis.enabled=false}（默认，或未配置）时注册空缓存实现；</li>
 *   <li>{@code app.redis.enabled=true} 时由 {@code QaCacheService}（带 Redis 异常降级）接管缓存。</li>
 * </ul>
 *
 * <p>两个 bean 的条件互斥：同一时刻容器中只有一个 {@link AnswerCache}。这里同时绑定
 * {@link CacheProperties}，保证 Redis 未启用时 {@code app.cache.*} 也有默认值可用。</p>
 */
@Configuration
@EnableConfigurationProperties(CacheProperties.class)
public class CacheConfig {

    @Bean
    @ConditionalOnProperty(name = "app.redis.enabled", havingValue = "false", matchIfMissing = true)
    public AnswerCache noOpAnswerCache() {
        return new NoOpAnswerCache();
    }
}
