package com.zhiyuan.kb.common.ratelimit;

import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;

/**
 * 基于 Redis ZSET 的分布式滑动窗口限流器（{@code app.rate-limit.redis-enabled=true} 时启用）。
 *
 * <p>Lua 脚本保证「清理过期成员 → 计数 → 写入」的原子性：</p>
 * <pre>
 * ZREMRANGEBYSCORE key -inf (now - window)   -- 移除滑出窗口的请求
 * count = ZCARD key
 * if count &lt; limit then ZADD key now member; PEXPIRE key window; return {1, 0}
 * else return {0, oldestScore}               -- 最早一次请求的毫秒时间戳，用于计算 Retry-After
 * </pre>
 *
 * <p>键为 {@code kb:ratelimit:{group}:{clientIp}}（由过滤器拼好 {@code key} 后加前缀）。
 * 同一毫秒内的多个请求用「毫秒时间戳:UUID」作为 ZSET member，避免成员冲突导致计数丢失。</p>
 *
 * <p>Redis 不可用（连接失败、超时、脚本异常、返回结构异常）时只记 warn 并回退到注入的内存
 * {@link SlidingWindowRateLimiter}，不影响接口可用性；Redis 恢复后自动重新使用 Redis 计数。</p>
 */
public class RedisSlidingWindowRateLimiter implements RateLimiter {

    private static final Logger log = LoggerFactory.getLogger(RedisSlidingWindowRateLimiter.class);

    /** Redis 限流键前缀：{@code kb:ratelimit:{group}:{clientIp}}。 */
    static final String KEY_PREFIX = "kb:ratelimit:";

    /** 滑动窗口 Lua 脚本：返回 {allowed, oldestScore}，oldestScore 为毫秒时间戳。 */
    static final String LUA_SCRIPT = """
            local key = KEYS[1]
            local now = tonumber(ARGV[1])
            local window = tonumber(ARGV[2])
            local limit = tonumber(ARGV[3])
            local member = ARGV[4]

            redis.call('ZREMRANGEBYSCORE', key, '-inf', now - window)
            local count = redis.call('ZCARD', key)
            if count < limit then
                redis.call('ZADD', key, now, member)
                redis.call('PEXPIRE', key, window)
                return {1, 0}
            end
            local oldest = redis.call('ZRANGE', key, 0, 0, 'WITHSCORES')
            local oldestScore = 0
            if oldest[2] then
                oldestScore = tonumber(oldest[2])
            end
            return {0, oldestScore}
            """;

    private static final DefaultRedisScript<List> SCRIPT = new DefaultRedisScript<>(LUA_SCRIPT, List.class);

    private final StringRedisTemplate redisTemplate;
    private final RateLimiter fallback;
    private final Clock clock;

    /**
     * @param redisTemplate Redis 模板（StringRedisTemplate 自动配置）
     * @param fallback      Redis 故障时的内存兜底限流器
     * @param clock         时钟；与兜底限流器保持一致，便于单测用固定时钟
     */
    public RedisSlidingWindowRateLimiter(StringRedisTemplate redisTemplate,
                                         RateLimiter fallback,
                                         Clock clock) {
        this.redisTemplate = redisTemplate;
        this.fallback = fallback;
        this.clock = clock;
    }

    @Override
    public boolean tryAcquire(String key, int limit, Duration window) {
        return tryAcquireWithRetryAfter(key, limit, window).allowed();
    }

    @Override
    public RateLimitDecision tryAcquireWithRetryAfter(String key, int limit, Duration window) {
        if (limit <= 0) {
            return RateLimitDecision.allow();
        }
        try {
            return tryAcquireInRedis(key, limit, window);
        } catch (RuntimeException e) {
            log.warn("Redis 限流执行失败，回退到内存限流 key={}: {}", key, e.getMessage());
            return fallback.tryAcquireWithRetryAfter(key, limit, window);
        }
    }

    private RateLimitDecision tryAcquireInRedis(String key, int limit, Duration window) {
        long now = clock.millis();
        long windowMillis = Math.max(0L, window.toMillis());
        String redisKey = KEY_PREFIX + key;
        // 同一毫秒内多个请求需要不同的 ZSET member，否则 ZADD 会覆盖而丢计数
        String member = now + ":" + UUID.randomUUID();
        List<?> result = redisTemplate.execute(SCRIPT, List.of(redisKey),
                String.valueOf(now), String.valueOf(windowMillis), String.valueOf(limit), member);
        Long allowed = elementAsLong(result, 0);
        if (allowed == null) {
            throw new IllegalStateException("限流脚本返回结果异常: " + result);
        }
        if (allowed != 0L) {
            return RateLimitDecision.allow();
        }
        Long oldestScore = elementAsLong(result, 1);
        long oldest = oldestScore == null || oldestScore <= 0L ? now : oldestScore;
        long retryAfterMillis = Math.max(1L, oldest + windowMillis - now);
        long retryAfterSeconds = Math.max(1L, (retryAfterMillis + 999L) / 1000L);
        return RateLimitDecision.reject(retryAfterSeconds);
    }

    /**
     * 兼容不同 Redis 客户端对 Lua 数组返回值的解码差异：整数可能直接是 {@code Long}，
     * 也可能经 StringRedisSerializer 反序列化成 {@code String}/{@code byte[]}。
     */
    private static Long elementAsLong(List<?> result, int index) {
        if (result == null || result.size() <= index) {
            return null;
        }
        Object value = result.get(index);
        if (value == null) {
            return null;
        }
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            if (value instanceof byte[] bytes) {
                return Long.parseLong(new String(bytes, StandardCharsets.UTF_8).trim());
            }
            if (value instanceof String text) {
                return Long.parseLong(text.trim());
            }
        } catch (NumberFormatException ignored) {
            return null;
        }
        return null;
    }
}
