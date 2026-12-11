package com.zhiyuan.kb.chat;

import java.util.function.Consumer;

/**
 * 大模型客户端：同步补全与流式补全两种调用方式。
 *
 * <p>流式用于 SSE 问答（前端逐字显示），同步用于 Day6 评测脚本（一次拿到完整答案更好统计）。</p>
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
}
