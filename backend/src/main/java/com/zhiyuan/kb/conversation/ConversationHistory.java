package com.zhiyuan.kb.conversation;

import java.util.List;

/**
 * 加载出的会话历史：摘要 + 最近若干条原文 + 拼好的 historyPrompt。
 *
 * @param summary        历史摘要（没有则为 null）
 * @param recentMessages 最近 maxHistoryMessages 条未摘要消息（按 id 升序）
 * @param historyPrompt  给大模型/改写 prompt 用的历史文本（格式「用户：…／助手：…」；无历史时为空串）
 */
public record ConversationHistory(String summary,
                                  List<MessageRow> recentMessages,
                                  String historyPrompt) {

    public ConversationHistory {
        recentMessages = recentMessages == null ? List.of() : List.copyOf(recentMessages);
        historyPrompt = historyPrompt == null ? "" : historyPrompt;
    }

    /** 是否有任何可用的历史上下文（摘要或最近消息）。 */
    public boolean isEmpty() {
        return historyPrompt.isBlank();
    }
}
