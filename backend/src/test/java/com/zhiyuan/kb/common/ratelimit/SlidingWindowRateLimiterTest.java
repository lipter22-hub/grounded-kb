package com.zhiyuan.kb.common.ratelimit;

import static org.assertj.core.api.Assertions.assertThat;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import org.junit.jupiter.api.Test;

/**
 * 滑动窗口限流器单元测试：用可变时钟验证窗口内计数、窗口滑动与 key 隔离。
 */
class SlidingWindowRateLimiterTest {

    private static final Duration WINDOW = Duration.ofSeconds(60);

    @Test
    void allowsUpToLimitWithinWindow() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(clock);

        assertThat(limiter.tryAcquire("ip:default", 3, WINDOW)).isTrue();
        assertThat(limiter.tryAcquire("ip:default", 3, WINDOW)).isTrue();
        assertThat(limiter.tryAcquire("ip:default", 3, WINDOW)).isTrue();
        assertThat(limiter.tryAcquire("ip:default", 3, WINDOW)).isFalse();
    }

    @Test
    void releasesCapacityAfterWindowSlides() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(clock);

        assertThat(limiter.tryAcquire("ip", 1, WINDOW)).isTrue();
        assertThat(limiter.tryAcquire("ip", 1, WINDOW)).isFalse();

        clock.advance(Duration.ofSeconds(60));
        assertThat(limiter.tryAcquire("ip", 1, WINDOW)).isTrue();
    }

    @Test
    void differentKeysAreCountedSeparately() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(clock);

        assertThat(limiter.tryAcquire("1.1.1.1:default", 1, WINDOW)).isTrue();
        assertThat(limiter.tryAcquire("2.2.2.2:default", 1, WINDOW)).isTrue();
        assertThat(limiter.tryAcquire("1.1.1.1:default", 1, WINDOW)).isFalse();
    }

    @Test
    void nonPositiveLimitMeansUnlimited() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(clock);

        for (int i = 0; i < 5; i++) {
            assertThat(limiter.tryAcquire("ip", 0, WINDOW)).isTrue();
            assertThat(limiter.tryAcquire("ip", -1, WINDOW)).isTrue();
        }
    }

    @Test
    void removesStaleKeysDuringPeriodicCleanup() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(clock);
        for (int i = 0; i < 400; i++) {
            assertThat(limiter.tryAcquire("old-" + i, 1, WINDOW)).isTrue();
        }

        clock.advance(Duration.ofSeconds(61));
        for (int i = 0; i < 400; i++) {
            assertThat(limiter.tryAcquire("new-" + i, 1, WINDOW)).isTrue();
        }

        // 周期清扫会删掉已过期且无时间戳的旧 key，内存不会随历史 IP 单调增长
        assertThat(limiter.keyCount()).isLessThanOrEqualTo(410);
    }

    @Test
    void capsKeyCountWhenCardinalityIsHigh() {
        MutableClock clock = new MutableClock(Instant.parse("2026-01-01T00:00:00Z"));
        SlidingWindowRateLimiter limiter = new SlidingWindowRateLimiter(clock);
        for (int i = 0; i < 10_100; i++) {
            assertThat(limiter.tryAcquire("ip-" + i, 1, WINDOW)).isTrue();
        }

        assertThat(limiter.keyCount()).isLessThanOrEqualTo(10_000 + 64);
    }

    /** 可手动拨动的时钟，用于模拟窗口滑动。 */
    static final class MutableClock extends Clock {

        private Instant instant;

        MutableClock(Instant initial) {
            this.instant = initial;
        }

        void advance(Duration duration) {
            instant = instant.plus(duration);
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
