package com.zhiyuan.kb.conversation;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 多轮会话配置（app.conversation.*）。
 *
 * <p>会话开启后，前端带上 {@code conversationId} 的问答会保存历史消息，并支持：
 * 历史注入 prompt、问题改写（Query Rewrite）与超长历史自动摘要。</p>
 */
@ConfigurationProperties(prefix = "app.conversation")
public class ConversationProperties {

    /** 是否开启多轮会话（关闭后不创建会话、不读写历史、不做改写）。 */
    private boolean enabled = true;

    /** 注入 prompt 的最近历史消息条数上限（user/assistant 各算一条）。 */
    private int maxHistoryMessages = 6;

    /** 未摘要消息数达到该阈值时触发摘要（默认每轮追加 2 条，8 条 ≈ 4 轮对话）。 */
    private int summaryThreshold = 8;

    /** 摘要时保留最后 N 条原文不参与摘要，避免最近上下文被压缩失真。 */
    private int summaryKeep = 4;

    /** 是否开启 Query Rewrite：结合历史把追问改写为独立可检索的问题。 */
    private boolean rewriteEnabled = true;

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public int getMaxHistoryMessages() {
        return maxHistoryMessages;
    }

    public void setMaxHistoryMessages(int maxHistoryMessages) {
        this.maxHistoryMessages = maxHistoryMessages;
    }

    public int getSummaryThreshold() {
        return summaryThreshold;
    }

    public void setSummaryThreshold(int summaryThreshold) {
        this.summaryThreshold = summaryThreshold;
    }

    public int getSummaryKeep() {
        return summaryKeep;
    }

    public void setSummaryKeep(int summaryKeep) {
        this.summaryKeep = summaryKeep;
    }

    public boolean isRewriteEnabled() {
        return rewriteEnabled;
    }

    public void setRewriteEnabled(boolean rewriteEnabled) {
        this.rewriteEnabled = rewriteEnabled;
    }
}
