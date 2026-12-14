package com.zhiyuan.kb.chat;

/**
 * 大模型返回的一次工具调用请求（OpenAI 兼容 {@code tool_calls} 数组中的一项）。
 *
 * @param id        工具调用 id（模型生成；回传 tool 消息时用 {@code tool_call_id} 对应）
 * @param name      工具名（对应 {@code function.name}）
 * @param arguments 工具参数（JSON 字符串，对应 {@code function.arguments}，可能为空串）
 */
public record LlmToolCall(String id, String name, String arguments) {
}
