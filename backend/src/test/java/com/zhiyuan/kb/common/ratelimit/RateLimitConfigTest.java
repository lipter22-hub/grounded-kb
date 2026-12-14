package com.zhiyuan.kb.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;

import java.time.Clock;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.data.redis.core.StringRedisTemplate;

/**
 * 限流条件装配测试：验证 app.rate-limit.redis-enabled 取默认/false/true 时注册的 RateLimiter 实现，
 * 以及 RateLimitProperties 的绑定。
 */
class RateLimitConfigTest {

    private final ApplicationContextRunner runner = new ApplicationContextRunner()
            .withUserConfiguration(RateLimitConfig.class);

    @Test
    void defaultRegistersInMemoryLimiter() {
        runner.run(context -> {
            assertThat(context).hasSingleBean(RateLimiter.class);
            assertThat(context.getBean(RateLimiter.class)).isInstanceOf(SlidingWindowRateLimiter.class);
            assertThat(context).hasSingleBean(Clock.class);
            RateLimitProperties properties = context.getBean(RateLimitProperties.class);
            assertThat(properties.isEnabled()).isTrue();
            assertThat(properties.isRedisEnabled()).isFalse();
            assertThat(properties.getWindowSeconds()).isEqualTo(60);
            assertThat(properties.getDefaultLimit()).isEqualTo(120);
            assertThat(properties.getChatLimit()).isEqualTo(20);
        });
    }

    @Test
    void explicitFalseRegistersInMemoryLimiter() {
        runner.withPropertyValues("app.rate-limit.redis-enabled=false")
                .run(context -> {
                    assertThat(context).hasSingleBean(RateLimiter.class);
                    assertThat(context.getBean(RateLimiter.class)).isInstanceOf(SlidingWindowRateLimiter.class);
                });
    }

    @Test
    void redisEnabledRegistersRedisLimiterAndBindsProperties() {
        runner.withBean(StringRedisTemplate.class, () -> mock(StringRedisTemplate.class))
                .withPropertyValues(
                        "app.rate-limit.redis-enabled=true",
                        "app.rate-limit.window-seconds=30",
                        "app.rate-limit.chat-limit=3",
                        "app.rate-limit.default-limit=50")
                .run(context -> {
                    assertThat(context).hasSingleBean(RateLimiter.class);
                    assertThat(context.getBean(RateLimiter.class)).isInstanceOf(RedisSlidingWindowRateLimiter.class);
                    RateLimitProperties properties = context.getBean(RateLimitProperties.class);
                    assertThat(properties.isRedisEnabled()).isTrue();
                    assertThat(properties.getWindowSeconds()).isEqualTo(30);
                    assertThat(properties.getChatLimit()).isEqualTo(3);
                    assertThat(properties.getDefaultLimit()).isEqualTo(50);
                });
    }

    @Test
    void redisEnabledWithoutRedisTemplateFailsFast() {
        runner.withPropertyValues("app.rate-limit.redis-enabled=true")
                .run(context -> assertThat(context).hasFailed());
    }
}
