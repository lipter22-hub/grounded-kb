package com.zhiyuan.kb.common.ratelimit;

import java.time.Clock;
import java.time.Duration;
import java.util.Deque;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import org.springframework.stereotype.Component;

/**
 * 单机滑动窗口限流器：为每个 key 维护统计窗口内的请求时间戳。
 *
 * <p>并发安全：同一个 key 的队列在 {@code synchronized} 块内读写，不同 key 互不影响；
 * 过期时间戳在每次请求时惰性清理。窗口内出现的 key 越多内存占用越大，单实例演示项目可接受。</p>
 */
@Component
public class SlidingWindowRateLimiter {

    private final Clock clock;
    private final Map<String, Deque<Long>> requestTimes = new ConcurrentHashMap<>();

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
    public boolean tryAcquire(String key, int limit, Duration window) {
        if (limit <= 0) {
            return true;
        }
        long now = clock.millis();
        long boundary = now - window.toMillis();
        Deque<Long> times = requestTimes.computeIfAbsent(key, ignored -> new ConcurrentLinkedDeque<>());
        synchronized (times) {
            while (!times.isEmpty() && times.peekFirst() <= boundary) {
                times.pollFirst();
            }
            if (times.size() >= limit) {
                return false;
            }
            times.addLast(now);
            return true;
        }
    }
}
