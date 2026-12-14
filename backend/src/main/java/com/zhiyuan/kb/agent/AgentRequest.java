package com.zhiyuan.kb.agent;

/**
 * Agent 问答请求（POST /api/agent/chat）。
 *
 * @param question 用户问题（必填，≤500 字）
 * @param topK     期望引用的知识库片段数量（可选；未指定时取 app.chat.top-k，越界夹取到 1~10）
 */
public record AgentRequest(String question, Integer topK) {
}
