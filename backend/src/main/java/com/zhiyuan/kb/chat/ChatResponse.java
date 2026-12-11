package com.zhiyuan.kb.chat;

import java.util.List;

/**
 * 问答结果。
 *
 * @param question  用户问题（已去除首尾空白）
 * @param refused   是否拒答（检索不到相关内容时为 true，此时 answer 为固定提示）
 * @param answer    模型回答（含 [n] 引用标记）
 * @param citations 引用来源列表，编号与回答中的 [n] 对应
 * @param latencyMs 本次问答耗时（毫秒）
 */
public record ChatResponse(String question,
                           boolean refused,
                           String answer,
                           List<ChatCitation> citations,
                           long latencyMs) {
}
