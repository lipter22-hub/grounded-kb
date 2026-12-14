package com.zhiyuan.kb.chat;

import java.util.List;
import java.util.Map;
import java.util.function.Consumer;

/**
 * 大模型客户端：同步补全、流式补全与带工具调用的同步补全三种调用方式。
 *
 * <p>流式用于 SSE 问答（前端逐字显示），同步用于 Day6 评测脚本（一次拿到完整答案更好统计）。</p>
 * <p>带工具调用的同步补全用于 Agent 模式（模型按需请求调用 knowledge_search/calculator/current_time）。</p>
 */
public interface LlmClient {

    /**
     * 同步补全：一次性返回完整回答。
     *
     * @param systemPrompt 系统提示词
     * @param userPrompt   用户提示词（已拼好资料与问题）
     * @return 模型回答文本
     */
    String complete(String systemPrompt, String userPrompt);

    /**
     * 流式补全：每收到一段文本就回调一次。
     *
     * @param systemPrompt 系统提示词
     * @param userPrompt   用户提示词
     * @param onDelta      增量文本回调
     */
    void stream(String systemPrompt, String userPrompt, Consumer<String> onDelta);

    /**
     * 带工具调用的同步补全（Agent 模式用，非流式）。
     *
     * <p>请求体按 OpenAI 兼容协议发送 {@code messages}（system + 传入的上下文消息）与 {@code tools}
     * （工具 JSON Schema 列表，{@code tool_choice=auto}）；响应解析 {@code choices[0].message.content}
     * 与 {@code tool_calls} 后返回，由调用方决定继续循环还是结束。</p>
     *
     * @param systemPrompt 系统提示词
     * @param messages     上下文消息（OpenAI 格式：role/content，assistant 可带 tool_calls，tool 带 tool_call_id）
     * @param tools        可用工具声明（OpenAI tools 数组格式）
     * @return 模型的文本输出与工具调用请求
     */
    LlmToolResponse completeWithTools(String systemPrompt, List<Map<String, Object>> messages,
                                      List<Map<String, Object>> tools);
}
