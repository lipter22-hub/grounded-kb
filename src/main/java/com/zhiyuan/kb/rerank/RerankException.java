package com.zhiyuan.kb.rerank;

/**
 * Rerank 调用失败异常：调用方（{@link RerankService}）捕获后降级为 RRF 顺序，不阻断问答链路。
 */
public class RerankException extends RuntimeException {

    /**
     * 构造异常。
     *
     * @param message 错误说明
     */
    public RerankException(String message) {
        super(message);
    }

    /**
     * 构造异常。
     *
     * @param message 错误说明
     * @param cause   原因
     */
    public RerankException(String message, Throwable cause) {
        super(message, cause);
    }
}
