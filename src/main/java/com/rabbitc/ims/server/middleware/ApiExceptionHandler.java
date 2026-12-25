package com.rabbitc.ims.server.middleware;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.util.Redact;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.http.converter.HttpMessageNotReadableException;
import org.springframework.web.HttpMediaTypeNotSupportedException;
import org.springframework.web.HttpRequestMethodNotSupportedException;
import org.springframework.web.bind.MethodArgumentNotValidException;
import org.springframework.web.bind.MissingRequestHeaderException;
import org.springframework.web.bind.MissingServletRequestParameterException;
import org.springframework.web.bind.ServletRequestBindingException;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import org.springframework.web.method.annotation.MethodArgumentTypeMismatchException;
import org.springframework.web.servlet.NoHandlerFoundException;
import org.springframework.web.servlet.resource.NoResourceFoundException;
import org.springframework.validation.BindException;

import java.util.Map;

/**
 * 全局统一异常处理：所有接口错误都收敛为 {@code {"message":"中文业务提示","status":<状态码>}}。
 *
 * <p>用于屏蔽内部异常类名、堆栈与底层语句片段；参数解析、请求体格式、请求方式错误
 * 转成固定业务提示，未预期异常仅在服务端记录脱敏摘要并返回统一 500 文案。
 */
@RestControllerAdvice
public class ApiExceptionHandler {

    /** 内部日志器，仅服务端可见。 */
    private static final Logger LOG = LoggerFactory.getLogger(ApiExceptionHandler.class);

    /** 创建统一异常处理对象。 */
    public ApiExceptionHandler() {}

    /** 请求内容无法解析时的统一提示。 */
    public static final String BAD_REQUEST_MESSAGE = "请求内容无法解析";

    /** 请求方式不受支持时的统一提示。 */
    public static final String METHOD_NOT_ALLOWED_MESSAGE = "请求方式不受支持";

    /** 资源不存在时的统一提示。 */
    public static final String NOT_FOUND_MESSAGE = "请求的内容不存在";

    /** 未预期异常的统一兜底提示。 */
    public static final String INTERNAL_ERROR_MESSAGE = "服务处理失败，请稍后重试";

    /**
     * 处理业务异常：沿用异常自带的状态码与业务提示。
     *
     * @param error 业务异常
     * @return 统一错误响应
     */
    @ExceptionHandler(ApiError.class)
    public ResponseEntity<Map<String, Object>> handleApiError(ApiError error) {
        return errorResponse(error.status(), error.getMessage());
    }

    /**
     * 处理参数解析、请求体格式与绑定类异常，不回显原始解析细节。
     *
     * @param ex 参数解析异常
     * @return 400 统一错误响应
     */
    @ExceptionHandler({
            HttpMessageNotReadableException.class,
            MethodArgumentNotValidException.class,
            BindException.class,
            MissingServletRequestParameterException.class,
            MissingRequestHeaderException.class,
            MethodArgumentTypeMismatchException.class,
            ServletRequestBindingException.class,
            HttpMediaTypeNotSupportedException.class
    })
    public ResponseEntity<Map<String, Object>> handleBadRequest(Exception ex) {
        LOG.debug("请求参数解析失败：{} - {}", ex.getClass().getSimpleName(),
                Redact.redact(String.valueOf(ex.getMessage())));
        return errorResponse(400, BAD_REQUEST_MESSAGE);
    }

    /**
     * 处理不被支持的访问方式。
     *
     * @param ex 请求方式异常
     * @return 405 统一错误响应
     */
    @ExceptionHandler(HttpRequestMethodNotSupportedException.class)
    public ResponseEntity<Map<String, Object>> handleMethodNotAllowed(
            HttpRequestMethodNotSupportedException ex) {
        return errorResponse(405, METHOD_NOT_ALLOWED_MESSAGE);
    }

    /**
     * 处理未匹配的接口与静态资源路径。
     *
     * @param ex 路径未找到异常
     * @return 404 统一错误响应
     */
    @ExceptionHandler({NoHandlerFoundException.class, NoResourceFoundException.class})
    public ResponseEntity<Map<String, Object>> handleNotFound(Exception ex) {
        return errorResponse(404, NOT_FOUND_MESSAGE);
    }

    /**
     * 兜底处理所有未预期异常：服务端记录脱敏摘要，外部只返回统一提示。
     *
     * @param ex 未预期异常
     * @return 500 统一错误响应
     */
    @ExceptionHandler(Exception.class)
    public ResponseEntity<Map<String, Object>> handleUnexpected(Exception ex) {
        LOG.error("服务处理失败：{} - {}", ex.getClass().getSimpleName(),
                Redact.redact(String.valueOf(ex.getMessage())));
        return errorResponse(500, INTERNAL_ERROR_MESSAGE);
    }

    /**
     * 构造固定形状的业务错误响应：{"message": "...", "status": <HTTP 状态码>}。
     *
     * @param status  HTTP 状态码
     * @param message 中文业务提示
     * @return 仅包含 message 与 status 字段的响应实体
     */
    public ResponseEntity<Map<String, Object>> errorResponse(int status, String message) {
        Map<String, Object> body = new java.util.LinkedHashMap<>();
        body.put("message", message == null || message.isBlank() ? INTERNAL_ERROR_MESSAGE : message);
        body.put("status", status);
        return ResponseEntity.status(status)
                .contentType(MediaType.APPLICATION_JSON)
                .body(body);
    }
}
