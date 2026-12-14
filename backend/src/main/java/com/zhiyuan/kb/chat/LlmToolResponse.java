package com.zhiyuan.kb.chat;

import java.util.List;

/**
 * 带工具调用能力的一次同步补全结果（Agent 模式用）。
 *
 * <p>模型可能返回普通文本（{@code content} 非空、{@code toolCalls} 为空），
 * 也可能请求调用工具（{@code toolCalls} 非空，{@code content} 可能为空），
 * 或者两者同时出现（部分模型会先输出一段说明再调工具）。</p>
 *
 * @param content   模型输出的文本（可能为 null）
 * @param toolCalls 模型请求的工具调用列表（永不为 null，可能为空列表）
 */
public record LlmToolResponse(String content, List<LlmToolCall> toolCalls) {

    public LlmToolResponse {
        toolCalls = toolCalls == null ? List.of() : List.copyOf(toolCalls);
    }

    /** 是否请求调用工具。 */
    public boolean hasToolCalls() {
        return !toolCalls.isEmpty();
    }
}
