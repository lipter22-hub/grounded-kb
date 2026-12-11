package com.zhiyuan.kb.chat;

/**
 * 问答请求。
 *
 * @param question 用户问题（必填，≤500 字）
 * @param topK     引用条数（可选，默认取配置值，范围 1~10）
 */
public record ChatRequest(String question, Integer topK) {
}
