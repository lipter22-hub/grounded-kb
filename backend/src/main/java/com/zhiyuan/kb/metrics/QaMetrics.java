package com.zhiyuan.kb.metrics;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;
import org.springframework.stereotype.Component;

import java.time.Duration;

/**
 * 问答链路业务指标（Micrometer，经 /actuator/prometheus 暴露）：
 * 请求量/拒答/缓存命中/时延、Agent 步数、限流拒绝次数。
 */
@Component
public class QaMetrics {

    private final MeterRegistry registry;

    public QaMetrics(MeterRegistry registry) {
        this.registry = registry;
    }

    /**
     * 记录一次问答请求。
     *
     * @param mode      sync / stream / agent
     * @param refused   是否拒答
     * @param cached    是否命中缓存
     * @param latencyMs 端到端耗时（毫秒）
     */
    public void recordChat(String mode, boolean refused, boolean cached, long latencyMs) {
        registry.counter("kb.qa.requests",
                "mode", mode,
                "refused", String.valueOf(refused),
                "cached", String.valueOf(cached)).increment();
        if (latencyMs >= 0) {
            Timer.builder("kb.qa.latency")
                    .tag("mode", mode)
                    .register(registry)
                    .record(Duration.ofMillis(latencyMs));
        }
    }

    /**
     * 记录缓存查询命中/未命中。
     */
    public void recordCache(boolean hit) {
        registry.counter("kb.qa.cache", "result", hit ? "hit" : "miss").increment();
    }

    /**
     * 记录一次 Agent 模式问答实际执行的工具步数。
     */
    public void recordAgentSteps(int steps) {
        registry.summary("kb.agent.steps").record(Math.max(steps, 0));
    }

    /**
     * 记录被限流拒绝的请求。
     */
    public void recordRateLimitRejected(String group) {
        registry.counter("kb.rate_limit.rejected", "group", group == null ? "default" : group).increment();
    }
}
