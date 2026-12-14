package com.zhiyuan.kb.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 问答缓存配置，对应 application.yml 的 {@code app.cache} 节点。
 *
 * <p>即使 Redis 未启用（默认）也会绑定这些属性，因此必须提供合理的默认值，
 * 避免 {@code app.redis.enabled=false} 时因缺少配置而启动失败。</p>
 */
@ConfigurationProperties(prefix = "app.cache")
public class CacheProperties {

    /** 正常答案缓存 TTL（秒）。 */
    private long ttlSeconds = 3600;

    /** 拒答结果缓存 TTL（秒），比正常答案短，避免语料更新后长时间返回旧拒答。 */
    private long negativeTtlSeconds = 60;

    /** 防击穿互斥锁 TTL（毫秒），预留给需要分布式锁的调用方。 */
    private long lockTtlMs = 5000;

    /** 等待防击穿锁的最长时间（毫秒），预留给需要分布式锁的调用方。 */
    private long lockWaitMs = 800;

    public long getTtlSeconds() {
        return ttlSeconds;
    }

    public void setTtlSeconds(long ttlSeconds) {
        this.ttlSeconds = ttlSeconds;
    }

    public long getNegativeTtlSeconds() {
        return negativeTtlSeconds;
    }

    public void setNegativeTtlSeconds(long negativeTtlSeconds) {
        this.negativeTtlSeconds = negativeTtlSeconds;
    }

    public long getLockTtlMs() {
        return lockTtlMs;
    }

    public void setLockTtlMs(long lockTtlMs) {
        this.lockTtlMs = lockTtlMs;
    }

    public long getLockWaitMs() {
        return lockWaitMs;
    }

    public void setLockWaitMs(long lockWaitMs) {
        this.lockWaitMs = lockWaitMs;
    }
}
