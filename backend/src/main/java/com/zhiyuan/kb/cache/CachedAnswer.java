package com.zhiyuan.kb.cache;

import com.zhiyuan.kb.chat.ChatCitation;

import java.util.List;

/**
 * 问答结果缓存值：只缓存答案文本、拒答标记与引用列表（不缓存会话元信息）。
 */
public record CachedAnswer(boolean refused, String answer, List<ChatCitation> citations) {
}
