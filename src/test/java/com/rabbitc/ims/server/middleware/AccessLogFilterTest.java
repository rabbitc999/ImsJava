package com.rabbitc.ims.server.middleware;

import ch.qos.logback.classic.Logger;
import ch.qos.logback.classic.spi.ILoggingEvent;
import ch.qos.logback.core.read.ListAppender;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.slf4j.LoggerFactory;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 访问日志最小化与敏感字段排除测试。
 */
class AccessLogFilterTest {

    /** 捕获 ims_http 日志的追加器。 */
    private ListAppender<ILoggingEvent> appender;

    /** 日志器实例。 */
    private Logger logger;

    /** 独立装配的模拟 MVC。 */
    private MockMvc mockMvc;

    /** 挂载日志捕获器并构建测试环境。 */
    @BeforeEach
    void setUp() {
        logger = (Logger) LoggerFactory.getLogger("ims_http");
        appender = new ListAppender<>();
        appender.start();
        logger.addAppender(appender);
        mockMvc = MockMvcBuilders.standaloneSetup(new LogProbeController())
                .setControllerAdvice(new ApiExceptionHandler())
                .addFilters(new AccessLogFilter())
                .build();
    }

    /** 移除日志捕获器，避免影响其它测试。 */
    @AfterEach
    void tearDown() {
        logger.detachAppender(appender);
        appender.stop();
    }

    /** 验证日志只含方法、路径、状态码、耗时与来源地址，不含查询串、请求头或请求体。 */
    @Test
    void accessLogExcludesQueryHeadersAndBody() throws Exception {
        mockMvc.perform(post("/api/items?api_key=SUPERSECRET_QUERY&page=2")
                        .header("Authorization", "Bearer SUPERSECRET_HEADER")
                        .header("X-Forwarded-For", "203.0.113.7, 10.0.0.1")
                        .contentType(MediaType.APPLICATION_JSON)
                        .content("{\"secretBody\":\"SUPERSECRET_BODY\"}"))
                .andExpect(status().isOk());

        assertEquals(1, appender.list.size());
        String line = appender.list.get(0).getFormattedMessage();
        assertTrue(line.contains("POST /api/items 200 "));
        assertTrue(line.contains("ms 203.0.113.7"));
        assertFalse(line.contains("api_key"));
        assertFalse(line.contains("SUPERSECRET_QUERY"));
        assertFalse(line.contains("SUPERSECRET_HEADER"));
        assertFalse(line.contains("SUPERSECRET_BODY"));
        assertFalse(line.contains("Authorization"));
    }

    /** 验证格式化方法对查询串和换行符做清洗。 */
    @Test
    void formatLineSanitizesPath() {
        String line = AccessLogFilter.formatLine("GET", "/api/a?token=xyz\r\nX-Evil: 1",
                404, 12, "127.0.0.1");
        assertTrue(line.startsWith("[ims] GET /api/a 404 12ms 127.0.0.1"));
        assertFalse(line.contains("xyz"));
        assertFalse(line.contains("X-Evil"));
        assertFalse(line.contains("\r"));
        assertFalse(line.contains("\n"));
    }

    /** 验证 500 响应走 error 级别、404 响应走 warn 级别。 */
    @Test
    void statusDrivesLogLevel() throws Exception {
        mockMvc.perform(get("/api/missing")).andExpect(status().isNotFound());
        mockMvc.perform(get("/api/boom")).andExpect(status().isInternalServerError());
        assertEquals(2, appender.list.size());
        assertEquals(ch.qos.logback.classic.Level.WARN, appender.list.get(0).getLevel());
        assertEquals(ch.qos.logback.classic.Level.ERROR, appender.list.get(1).getLevel());
    }

    /** 仅用于生成不同状态码的测试控制器。 */
    @RestController
    static class LogProbeController {

        /** 正常返回以记录 200。 */
        @PostMapping("/api/items")
        public String create(@RequestBody String body) {
            return "ok";
        }

        /** 抛出未预期异常以记录 500。 */
        @GetMapping("/api/boom")
        public String boom() {
            throw new IllegalStateException("server failure");
        }
    }
}
