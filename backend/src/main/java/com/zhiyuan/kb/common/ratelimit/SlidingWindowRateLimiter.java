package com.zhiyuan.kb.common.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.Deque;
import java.util.Iterator;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 单机滑动窗口限流器：为每个 key 维护统计窗口内的请求时间戳。
 *
 * <p>并发安全：同一个 key 的队列在 {@code synchronized} 块内读写，不同 key 互不影响。</p>
 *
 * <p>内存治理（防止高基数 IP 把内存吃满）：
 * ① 每 {@link #CLEANUP_INTERVAL} 次请求做一次全量清扫，删除过期时间戳与已空的 key；
 * ② 活跃 key 数超过 {@link #MAX_KEYS} 时，按「最近一次请求时间」淘汰最旧的 key，保证内存有上界。
 * 单机演示足够；多实例部署时由 {@link RedisSlidingWindowRateLimiter} 承担计数，本类同时作为
 * Redis 故障时的内存兜底。</p>
 */
public class SlidingWindowRateLimiter implements RateLimiter {

    /** 每多少次请求触发一次全量清扫。 */
    private static final int CLEANUP_INTERVAL = 64;

    /** 允许保留的 key 上限（高基数 IP 场景的兜底淘汰阈值）。 */
    private static final int MAX_KEYS = 10_000;

    private final Clock clock;
    private final Map<String, Deque<Long>> requestTimes = new ConcurrentHashMap<>();
    private final AtomicLong requestCounter = new AtomicLong();

    public SlidingWindowRateLimiter(Clock clock) {
        this.clock = clock;
    }

    /**
     * 尝试获取一个令牌。
     *
     * @param key    限流键（如 IP + 接口分组）
     * @param limit  窗口内允许的最大请求数；非正数表示不限流
     * @param window 统计窗口
     * @return true 表示放行，false 表示超限
     */
    @Override
    public boolean tryAcquire(String key, int limit, Duration window) {
        return tryAcquireWithRetryAfter(key, limit, window).allowed();
    }

    /**
     * 尝试获取一个令牌；被拒绝时按「最早一次请求滑出窗口的时间」计算 Retry-After。
     */
    @Override
    public RateLimitDecision tryAcquireWithRetryAfter(String key, int limit, Duration window) {
        if (limit <= 0) {
            return RateLimitDecision.allow();
        }
        long now = clock.millis();
        long windowMillis = Math.max(0L, window.toMillis());
        long boundary = now - windowMillis;
        Deque<Long> times = requestTimes.computeIfAbsent(key, ignored -> new ArrayDeque<>());
        long retryAfterMillis = 0L;
        synchronized (times) {
            evictExpired(times, boundary);
            if (times.size() >= limit) {
                // 最早一次请求滑出窗口后才会空出名额（evictExpired 保证队首时间戳 > boundary）
                long oldest = times.peekFirst() == null ? now : times.peekFirst();
                retryAfterMillis = Math.max(1L, oldest + windowMillis - now);
            } else {
                times.addLast(now);
            }
        }
        if (retryAfterMillis > 0L) {
            return RateLimitDecision.reject((retryAfterMillis + 999L) / 1000L);
        }
        if (requestCounter.incrementAndGet() % CLEANUP_INTERVAL == 0) {
            cleanup(now, windowMillis);
        }
        return RateLimitDecision.allow();
    }

    /** 当前保留的 key 数量（仅测试用）。 */
    int keyCount() {
        return requestTimes.size();
    }

    /**
     * 全量清扫：清掉所有 key 的过期时间戳与空 key；活跃 key 超过上限时淘汰最久未访问的 key。
     */
    private void cleanup(long now, long windowMillis) {
        long boundary = now - windowMillis;
        Iterator<Map.Entry<String, Deque<Long>>> iterator = requestTimes.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<String, Deque<Long>> entry = iterator.next();
            Deque<Long> times = entry.getValue();
            synchronized (times) {
                evictExpired(times, boundary);
                if (times.isEmpty()) {
                    iterator.remove();
                }
            }
        }
        int overflow = requestTimes.size() - MAX_KEYS;
        if (overflow > 0) {
            requestTimes.entrySet().stream()
                    .sorted(Comparator.comparingLong(entry -> lastActivity(entry.getValue())))
                    .limit(overflow)
                    .map(Map.Entry::getKey)
                    .toList()
                    .forEach(requestTimes::remove);
        }
    }

    private static long lastActivity(Deque<Long> times) {
        synchronized (times) {
            return times.isEmpty() ? Long.MIN_VALUE : times.peekLast();
        }
    }

    private static void evictExpired(Deque<Long> times, long boundary) {
        while (!times.isEmpty() && times.peekFirst() <= boundary) {
            times.pollFirst();
        }
    }
}
