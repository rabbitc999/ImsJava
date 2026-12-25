package com.rabbitc.ims.server.middleware;

import com.rabbitc.ims.common.ApiError;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 全局异常响应形状与信息脱敏测试。
 */
class ApiExceptionHandlerTest {

    /** 独立装配的模拟控制器，避免依赖完整容器。 */
    private MockMvc mockMvc;

    /** 初始化独立 Spring MVC 环境。 */
    @BeforeEach
    void setUp() {
        mockMvc = MockMvcBuilders.standaloneSetup(new ErrorProbeController())
                .setControllerAdvice(new ApiExceptionHandler())
                .build();
    }

    /** 验证业务异常按自身状态码与中文提示输出统一形状。 */
    @Test
    void apiErrorReturnsBusinessMessageAndStatus() throws Exception {
        mockMvc.perform(get("/probe/business"))
                .andExpect(status().isForbidden())
                .andExpect(jsonPath("$.message").value("没有执行此操作的权限"))
                .andExpect(jsonPath("$.status").value(403));
    }

    /** 验证非法请求体转化为业务提示，不泄露解析器与异常类名。 */
    @Test
    void invalidJsonReturnsSafeBadRequest() throws Exception {
        String body = mockMvc.perform(post("/probe/json")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{broken json"))
                .andExpect(status().isBadRequest())
                .andExpect(jsonPath("$.message").value(ApiExceptionHandler.BAD_REQUEST_MESSAGE))
                .andExpect(jsonPath("$.status").value(400))
                .andReturn().getResponse().getContentAsString();
        assertFalse(body.contains("HttpMessageNotReadableException"));
        assertFalse(body.contains("Exception"));
    }

    /** 验证不支持的请求方式返回 405 业务提示。 */
    @Test
    void wrongMethodReturnsSafeMessage() throws Exception {
        mockMvc.perform(post("/probe/business"))
                .andExpect(status().isMethodNotAllowed())
                .andExpect(jsonPath("$.message").value(ApiExceptionHandler.METHOD_NOT_ALLOWED_MESSAGE))
                .andExpect(jsonPath("$.status").value(405));
    }

    /** 验证未预期异常仅返回兜底文案，不泄露异常类名或底层语句。 */
    @Test
    void unexpectedExceptionReturnsGenericMessage() throws Exception {
        String body = mockMvc.perform(get("/probe/crash"))
                .andExpect(status().isInternalServerError())
                .andExpect(jsonPath("$.message").value(ApiExceptionHandler.INTERNAL_ERROR_MESSAGE))
                .andExpect(jsonPath("$.status").value(500))
                .andReturn().getResponse().getContentAsString();
        assertFalse(body.contains("RuntimeException"));
        assertFalse(body.contains("SELECT"));
        assertFalse(body.contains("password"));
    }

    /** 仅用于触发各类异常的测试控制器。 */
    @RestController
    static class ErrorProbeController {

        /** 抛出业务权限异常。 */
        @GetMapping("/probe/business")
        public String business() {
            throw ApiError.forbidden("没有执行此操作的权限");
        }

        /** 接收 JSON 请求体以触发解析异常。 */
        @PostMapping("/probe/json")
        public String json(@RequestBody MapRequest request) {
            return request.value();
        }

        /** 抛出未预期异常。 */
        @GetMapping("/probe/crash")
        public String crash() {
            throw new IllegalStateException("SELECT password FROM secret_table");
        }
    }

    /** 测试请求体载体。 */
    public record MapRequest(
            /** 示例字段。 */
            String value
    ) {}
}
