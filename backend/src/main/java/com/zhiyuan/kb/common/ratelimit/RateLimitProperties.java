package com.zhiyuan.kb.common.ratelimit;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 限流配置，对应 application.yml 的 app.rate-limit 节点。
 *
 * <p>采用「客户端 IP + 接口分组」的滑动窗口计数：问答接口 /api/chat/** 使用 chat-limit
 * （模型调用成本高，单独收紧），其余 /api/** 使用 default-limit。单机内存实现，适合当前单实例部署。</p>
 */
@ConfigurationProperties(prefix = "app.rate-limit")
public class RateLimitProperties {

    /** 是否开启限流。 */
    private boolean enabled = true;

    /** 统计窗口长度（秒）。 */
    private int windowSeconds = 60;

    /** 普通 /api/** 接口每窗口允许的请求数。 */
    private int defaultLimit = 120;

    /** 问答接口 /api/chat/** 每窗口允许的请求数。 */
    private int chatLimit = 20;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getWindowSeconds() {
        return windowSeconds;
    }

    public void setWindowSeconds(int windowSeconds) {
        this.windowSeconds = windowSeconds;
    }

    public int getDefaultLimit() {
        return defaultLimit;
    }

    public void setDefaultLimit(int defaultLimit) {
        this.defaultLimit = defaultLimit;
    }

    public int getChatLimit() {
        return chatLimit;
    }

    public void setChatLimit(int chatLimit) {
        this.chatLimit = chatLimit;
    }
}
