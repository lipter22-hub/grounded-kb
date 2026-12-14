package com.zhiyuan.kb.chat;

import java.util.List;

/**
 * 问答结果。
 *
 * @param question       用户问题（已去除首尾空白）
 * @param refused        是否拒答（检索不到相关内容时为 true，此时 answer 为固定提示）
 * @param answer         模型回答（含 [n] 引用标记）
 * @param citations      引用来源列表，编号与回答中的 [n] 对应
 * @param latencyMs      本次问答耗时（毫秒）
 * @param conversationId 会话 id（会话开启时总是真实 id 的字符串形式；仅会话未启用/单轮问答时为 null；
 *                       用字符串避免前端 JS 大整数精度问题）
 * @param rewrittenQuery 结合历史改写后的问题（未改写或命中缓存未改写时为 null）
 * @param cached         是否命中问答缓存（命中时为 true，此时不检索、不调大模型）
 */
public record ChatResponse(String question,
                           boolean refused,
                           String answer,
                           List<ChatCitation> citations,
                           long latencyMs,
                           String conversationId,
                           String rewrittenQuery,
                           Boolean cached) {

    /** 兼容旧调用（不感知会话/改写/缓存）的构造器。 */
    public ChatResponse(String question, boolean refused, String answer, List<ChatCitation> citations, long latencyMs) {
        this(question, refused, answer, citations, latencyMs, null, null, null);
    }
}
