package com.rabbitc.ims.common;

/**
 * 统一业务异常：对外只输出 HTTP 状态码与中文业务提示，不泄露异常类名、SQL 或堆栈。
 * 与现网契约一致，错误响应形状为 {@code {"message":"...","status":<HTTP 状态码>}}，
 * 前端按 message 展示业务提示。
 */
public class ApiError extends RuntimeException {

    /** HTTP 状态码。 */
    private final int status;

    /** 对外展示的中文业务提示。 */
    private final String message;

    /**
     * 构造业务异常。
     *
     * @param status  HTTP 状态码
     * @param message 中文业务提示
     */
    public ApiError(int status, String message) {
        super(message);
        this.status = status;
        this.message = message == null ? "请求处理失败" : message;
    }

    /** 构造 400 业务错误。 */
    public static ApiError badRequest(String message) {
        return new ApiError(400, message);
    }

    /** 构造 401 未登录或登录失效错误。 */
    public static ApiError unauthorized(String message) {
        return new ApiError(401, message);
    }

    /** 构造 403 无权限错误。 */
    public static ApiError forbidden(String message) {
        return new ApiError(403, message);
    }

    /** 构造 404 资源不存在错误。 */
    public static ApiError notFound(String message) {
        return new ApiError(404, message);
    }

    /** 构造 409 冲突错误。 */
    public static ApiError conflict(String message) {
        return new ApiError(409, message);
    }

    /** 构造 500 服务内部错误，对外使用统一兜底文案。 */
    public static ApiError internal(String message) {
        return new ApiError(500, message == null ? "服务处理失败，请稍后重试" : message);
    }

    /** 返回 HTTP 状态码。 */
    public int status() {
        return status;
    }

    /** 返回对外提示语。 */
    @Override
    public String getMessage() {
        return message;
    }
}
