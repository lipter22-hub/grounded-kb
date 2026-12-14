package com.zhiyuan.kb.common.ratelimit;

import java.time.Clock;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 限流装配：绑定配置、注册可注入的时钟（单测可替换成固定时钟），并按
 * {@code app.rate-limit.redis-enabled} 注册唯一的 {@link RateLimiter}：
 *
 * <ul>
 *   <li>{@code false}（默认）：单机内存滑动窗口，适合单实例部署；</li>
 *   <li>{@code true}：Redis ZSET 分布式滑动窗口（多实例共享计数），Redis 故障时自动回退到
 *       一个进程内的内存滑动窗口。</li>
 * </ul>
 */
@Configuration
@EnableConfigurationProperties(RateLimitProperties.class)
public class RateLimitConfig {

    @Bean
    public Clock clock() {
        return Clock.systemUTC();
    }

    /** 默认（或显式关闭 Redis 限流）：纯内存滑动窗口。 */
    @Bean
    @ConditionalOnProperty(prefix = "app.rate-limit", name = "redis-enabled",
            havingValue = "false", matchIfMissing = true)
    public RateLimiter inMemoryRateLimiter(Clock clock) {
        return new SlidingWindowRateLimiter(clock);
    }

    /** 启用 Redis 分布式限流：Redis 计数 + 内存兜底。 */
    @Bean
    @ConditionalOnProperty(prefix = "app.rate-limit", name = "redis-enabled", havingValue = "true")
    public RateLimiter redisRateLimiter(StringRedisTemplate redisTemplate, Clock clock) {
        return new RedisSlidingWindowRateLimiter(redisTemplate, new SlidingWindowRateLimiter(clock), clock);
    }
}
