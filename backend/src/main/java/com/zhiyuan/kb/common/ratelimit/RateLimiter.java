package com.zhiyuan.kb.common.ratelimit;

import java.time.Duration;

/**
 * 限流器抽象：单机内存实现（{@link SlidingWindowRateLimiter}）与 Redis 分布式实现
 * （{@link RedisSlidingWindowRateLimiter}）都实现该接口，由 {@link RateLimitConfig} 按
 * {@code app.rate-limit.redis-enabled} 选择唯一实现。
 */
public interface RateLimiter {

    /**
     * 尝试获取一个令牌。
     *
     * @param key    限流键（如 {@code group:ip}）
     * @param limit  窗口内允许的最大请求数；非正数表示不限流
     * @param window 统计窗口
     * @return true 表示放行，false 表示超限
     */
    boolean tryAcquire(String key, int limit, Duration window);

    /**
     * 尝试获取一个令牌，并在超限时返回建议的 Retry-After（秒）。
     *
     * <p>默认实现退化为「拒绝时返回整个窗口长度」，便于简单实现只覆盖 {@link #tryAcquire}；
     * 滑动窗口实现可根据最早一次请求的时间算出更精确的重试等待时间。</p>
     */
    default RateLimitDecision tryAcquireWithRetryAfter(String key, int limit, Duration window) {
        if (tryAcquire(key, limit, window)) {
            return RateLimitDecision.allow();
        }
        return RateLimitDecision.reject(Math.max(1L, window.toSeconds()));
    }
}
