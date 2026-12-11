package com.zhiyuan.kb.embedding;

/**
 * 向量化过程中的可预期异常（网络重试耗尽、返回维度不符、返回数量不对等）。
 *
 * <p>消息面向用户展示（会写入 document.error_message），不要携带密钥等敏感信息。</p>
 */
public class EmbeddingException extends RuntimeException {

    public EmbeddingException(String message) {
        super(message);
    }

    public EmbeddingException(String message, Throwable cause) {
        super(message, cause);
    }
}
