package com.zhiyuan.kb.common.api;

/**
 * 统一响应结构：所有对外接口都返回该结构，便于前端与调用方统一处理。
 *
 * @param code    业务状态码，默认与 HTTP 状态码保持一致
 * @param message 结果说明
 * @param data    业务数据，失败时为 null
 * @param <T>     业务数据类型
 */
public record ApiResponse<T>(int code, String message, T data) {

    /**
     * 构造成功响应。
     *
     * @param data 业务数据
     * @return 成功响应
     */
    public static <T> ApiResponse<T> success(T data) {
        return new ApiResponse<>(200, "success", data);
    }

    /**
     * 构造失败响应。
     *
     * @param code    业务状态码
     * @param message 错误说明
     * @return 失败响应
     */
    public static <T> ApiResponse<T> error(int code, String message) {
        return new ApiResponse<>(code, message, null);
    }
}
