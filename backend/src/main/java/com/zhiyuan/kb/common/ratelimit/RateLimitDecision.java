package com.zhiyuan.kb.common.ratelimit;

/**
 * 一次限流判定的结果。
 *
 * @param allowed           是否放行
 * @param retryAfterSeconds 被拒绝时建议客户端等待的秒数（>= 1）；放行时为 0
 */
public record RateLimitDecision(boolean allowed, long retryAfterSeconds) {

    public RateLimitDecision {
        if (allowed) {
            retryAfterSeconds = 0L;
        } else if (retryAfterSeconds < 1L) {
            retryAfterSeconds = 1L;
        }
    }

    public static RateLimitDecision allow() {
        return new RateLimitDecision(true, 0L);
    }

    public static RateLimitDecision reject(long retryAfterSeconds) {
        return new RateLimitDecision(false, Math.max(1L, retryAfterSeconds));
    }
}
