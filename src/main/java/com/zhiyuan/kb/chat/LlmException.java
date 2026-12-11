package com.zhiyuan.kb.chat;

/**
 * 大模型调用失败异常。
 */
public class LlmException extends RuntimeException {

    /**
     * 构造异常。
     *
     * @param message 错误说明
     */
    public LlmException(String message) {
        super(message);
    }

    /**
     * 构造异常。
     *
     * @param message 错误说明
     * @param cause   原因
     */
    public LlmException(String message, Throwable cause) {
        super(message, cause);
    }
}
