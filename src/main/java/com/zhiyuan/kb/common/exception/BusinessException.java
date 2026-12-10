package com.zhiyuan.kb.common.exception;

import org.springframework.http.HttpStatus;

/**
 * 业务异常：可预期的参数/流程错误，由全局异常处理器转换为统一响应。
 */
public class BusinessException extends RuntimeException {

    private final HttpStatus status;
    private final int code;

    /**
     * 以 400 状态码构造业务异常。
     *
     * @param message 错误说明
     */
    public BusinessException(String message) {
        this(HttpStatus.BAD_REQUEST, message);
    }

    /**
     * 指定 HTTP 状态码构造业务异常。
     *
     * @param status  HTTP 状态码
     * @param message 错误说明
     */
    public BusinessException(HttpStatus status, String message) {
        super(message);
        this.status = status;
        this.code = status.value();
    }

    public HttpStatus getStatus() {
        return status;
    }

    public int getCode() {
        return code;
    }
}
