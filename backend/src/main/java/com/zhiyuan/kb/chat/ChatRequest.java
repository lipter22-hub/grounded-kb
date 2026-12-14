package com.zhiyuan.kb.chat;

/**
 * 问答请求。
 *
 * @param question       用户问题（必填，≤500 字）
 * @param topK           引用条数（可选，默认取配置值，范围 1~10）
 * @param conversationId 会话 id（可选；会话开启时为空/非法会新建会话并在响应里返回真实 id；
 *                       仅会话功能关闭时为空才表示单轮问答）
 */
public record ChatRequest(String question, Integer topK, String conversationId) {

    /** 兼容旧调用（不带 conversationId）的构造器：会话开启时由服务端新建会话并返回 id。 */
    public ChatRequest(String question, Integer topK) {
        this(question, topK, null);
    }
}
