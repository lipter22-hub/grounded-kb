package com.zhiyuan.kb.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.RedisConnectionFailureException;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

/**
 * RedisSlidingWindowRateLimiter 单元测试：用可控的 StringRedisTemplate 替身验证 Lua 调用的键/参数、
 * 返回值解码（Long / String）、Retry-After 计算、异常与异常结果回退内存限流器，以及非正 limit 短路。
 */
class RedisSlidingWindowRateLimiterTest {

    private static final Duration WINDOW = Duration.ofSeconds(60);
    private static final long NOW = 1_700_000_000_000L;
    private static final Clock CLOCK = Clock.fixed(Instant.ofEpochMilli(NOW), ZoneOffset.UTC);

    private FakeStringRedisTemplate redis;
    private MutableClock fallbackClock;
    private RedisSlidingWindowRateLimiter limiter;

    @BeforeEach
    void setUp() {
        redis = new FakeStringRedisTemplate();
        fallbackClock = new MutableClock(Instant.ofEpochMilli(NOW));
        SlidingWindowRateLimiter fallback = new SlidingWindowRateLimiter(fallbackClock);
        limiter = new RedisSlidingWindowRateLimiter(redis, fallback, CLOCK);
    }

    @Test
    void allowsWhenScriptReturnsAllowedAndSendsExpectedKeyAndArgs() {
        redis.result = List.of(1L, 0L);

        assertThat(limiter.tryAcquire("chat:1.2.3.4", 2, WINDOW)).isTrue();

        assertThat(redis.calls).isEqualTo(1);
        assertThat(redis.lastKeys).containsExactly("kb:ratelimit:chat:1.2.3.4");
        assertThat(redis.lastArgs).hasSize(4);
        assertThat(redis.lastArgs.get(0)).isEqualTo(String.valueOf(NOW));
        assertThat(redis.lastArgs.get(1)).isEqualTo("60000");
        assertThat(redis.lastArgs.get(2)).isEqualTo("2");
        assertThat((String) redis.lastArgs.get(3)).matches(NOW + ":[0-9a-f-]{36}");
        assertThat(redis.lastScript).isNotNull();
        assertThat(redis.lastScript.getScriptAsString())
                .contains("ZREMRANGEBYSCORE")
                .contains("ZCARD")
                .contains("ZADD")
                .contains("PEXPIRE")
                .contains("WITHSCORES");
        assertThat(redis.lastScript.getResultType()).isEqualTo(List.class);
    }

    @Test
    void rejectsWhenScriptReturnsDeniedAndComputesRetryAfterFromOldestScore() {
        // 最早一次请求发生在 15 秒前，窗口 60 秒 → 还需等待 45 秒
        redis.result = List.of(0L, NOW - 15_000L);

        RateLimitDecision decision = limiter.tryAcquireWithRetryAfter("default:1.2.3.4", 2, WINDOW);

        assertThat(decision.allowed()).isFalse();
        assertThat(decision.retryAfterSeconds()).isEqualTo(45);
        assertThat(limiter.tryAcquire("default:1.2.3.4", 2, WINDOW)).isFalse();
    }

    @Test
    void retryAfterRoundsUpToWholeSeconds() {
        // 还剩 1 毫秒 → 向上取整为 1 秒
        redis.result = List.of(0L, NOW - 59_999L);
        assertThat(limiter.tryAcquireWithRetryAfter("k", 1, WINDOW).retryAfterSeconds()).isEqualTo(1);

        // 还剩 30 秒
        redis.result = List.of(0L, NOW - 30_000L);
        assertThat(limiter.tryAcquireWithRetryAfter("k", 1, WINDOW).retryAfterSeconds()).isEqualTo(30);
    }

    @Test
    void retryAfterFallsBackToFullWindowWhenOldestScoreMissingOrZero() {
        redis.result = List.of(0L, 0L);
        assertThat(limiter.tryAcquireWithRetryAfter("k", 1, WINDOW).retryAfterSeconds()).isEqualTo(60);

        redis.result = List.of(0L);
        assertThat(limiter.tryAcquireWithRetryAfter("k", 1, WINDOW).retryAfterSeconds()).isEqualTo(60);

        redis.result = List.of(0L, "not-a-number");
        assertThat(limiter.tryAcquireWithRetryAfter("k", 1, WINDOW).retryAfterSeconds()).isEqualTo(60);
    }

    @Test
    void decodesStringEncodedScriptResults() {
        // StringRedisSerializer 可能把 Lua 返回的数字解码成字符串
        redis.result = List.of("1", "0");
        assertThat(limiter.tryAcquire("k", 2, WINDOW)).isTrue();

        redis.result = List.of("0", String.valueOf(NOW - 30_000L));
        RateLimitDecision decision = limiter.tryAcquireWithRetryAfter("k", 2, WINDOW);
        assertThat(decision.allowed()).isFalse();
        assertThat(decision.retryAfterSeconds()).isEqualTo(30);
    }

    @Test
    void malformedScriptResultFallsBackToInMemoryLimiter() {
        redis.result = List.of();

        assertThat(limiter.tryAcquire("default:9.9.9.9", 1, WINDOW)).isTrue();
        RateLimitDecision denied = limiter.tryAcquireWithRetryAfter("default:9.9.9.9", 1, WINDOW);

        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterSeconds()).isEqualTo(60);
        assertThat(redis.calls).isEqualTo(2);
    }

    @Test
    void nullScriptResultFallsBackToInMemoryLimiter() {
        redis.result = null;

        assertThat(limiter.tryAcquire("default:9.9.9.9", 1, WINDOW)).isTrue();
        assertThat(limiter.tryAcquire("default:9.9.9.9", 1, WINDOW)).isFalse();
    }

    @Test
    void redisFailureFallsBackToInMemoryLimiter() {
        redis.failure = new RedisConnectionFailureException("connection refused");

        assertThat(limiter.tryAcquire("default:1.1.1.1", 1, WINDOW)).isTrue();
        RateLimitDecision denied = limiter.tryAcquireWithRetryAfter("default:1.1.1.1", 1, WINDOW);

        assertThat(denied.allowed()).isFalse();
        assertThat(denied.retryAfterSeconds()).isEqualTo(60);
        assertThat(redis.calls).isEqualTo(2);
        // 其它 IP 不受影响
        assertThat(limiter.tryAcquire("default:2.2.2.2", 1, WINDOW)).isTrue();
    }

    @Test
    void nonPositiveLimitAllowsWithoutCallingRedis() {
        assertThat(limiter.tryAcquire("k", 0, WINDOW)).isTrue();
        assertThat(limiter.tryAcquire("k", -1, WINDOW)).isTrue();
        assertThat(limiter.tryAcquireWithRetryAfter("k", 0, WINDOW).allowed()).isTrue();

        assertThat(redis.calls).isZero();
    }

    @Test
    void membersAreUniqueWithinSameMillisecond() {
        redis.result = List.of(1L, 0L);

        limiter.tryAcquire("k", 5, WINDOW);
        String firstMember = (String) redis.lastArgs.get(3);
        limiter.tryAcquire("k", 5, WINDOW);
        String secondMember = (String) redis.lastArgs.get(3);

        assertThat(redis.calls).isEqualTo(2);
        assertThat(firstMember).isNotEqualTo(secondMember);
        assertThat(firstMember).startsWith(NOW + ":");
    }

    @Test
    void zeroWindowIsClampedToZeroMillis() {
        redis.result = List.of(1L, 0L);

        assertThat(limiter.tryAcquire("k", 1, Duration.ZERO)).isTrue();

        assertThat(redis.lastArgs.get(1)).isEqualTo("0");
    }

    /** 可记录调用参数并按预设返回/抛错的 StringRedisTemplate 替身（不连接真实 Redis）。 */
    private static final class FakeStringRedisTemplate extends StringRedisTemplate {

        private RedisScript<?> lastScript;
        private List<String> lastKeys;
        private List<Object> lastArgs;
        private List<?> result;
        private RuntimeException failure;
        private int calls;

        @Override
        @SuppressWarnings("unchecked")
        public <T> T execute(RedisScript<T> script, List<String> keys, Object... args) {
            this.calls++;
            this.lastScript = script;
            this.lastKeys = List.copyOf(keys);
            this.lastArgs = List.of(args);
            if (failure != null) {
                throw failure;
            }
            return (T) result;
        }
    }

    /** 可手动拨动的时钟。 */
    private static final class MutableClock extends Clock {

        private Instant instant;

        MutableClock(Instant initial) {
            this.instant = initial;
        }

        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return instant;
        }
    }
}
