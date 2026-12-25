package com.rabbitc.ims.server.middleware;

import com.rabbitc.ims.server.config.AppConfig;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.http.ResponseEntity;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.content;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * 静态资源托管、路径穿越拦截与身份选择页转义测试。
 */
class StaticResourceHandlerTest {

    /** 临时工作目录。 */
    @TempDir
    Path baseDir;

    /** 静态根目录。 */
    private Path staticRoot;

    /** 初始化各端静态目录与测试文件。 */
    @BeforeEach
    void setUp() throws Exception {
        staticRoot = baseDir.resolve("static");
        Files.createDirectories(staticRoot.resolve("assets"));
        Files.createDirectories(baseDir.resolve("teacher"));
        Files.createDirectories(baseDir.resolve("student"));
        Files.writeString(baseDir.resolve("secret.txt"), "TOP_SECRET_OUTSIDE");
        Files.writeString(staticRoot.resolve("index.html"), "<html>admin-home</html>", StandardCharsets.UTF_8);
        Files.writeString(staticRoot.resolve("assets/app.js"), "console.log('ok')", StandardCharsets.UTF_8);
        Files.writeString(baseDir.resolve("teacher/index.html"), "<html>teacher-home</html>", StandardCharsets.UTF_8);
        Files.writeString(baseDir.resolve("student/index.html"), "<html>student-home</html>", StandardCharsets.UTF_8);
    }

    /** 构造指向临时目录的配置。 */
    private AppConfig config(String mergeMode) {
        AppConfig defaults = AppConfig.defaults();
        return new AppConfig(
                new AppConfig.ServerConfig("127.0.0.1", 8080, "127.0.0.1", 8081, "127.0.0.1", 8082,
                        true, true, true, "static", "teacher", "student", false, mergeMode),
                defaults.database(), defaults.redis(), defaults.rabbitmq(), defaults.cache(),
                defaults.auth(), defaults.ai(), defaults.payment(), defaults.logging(),
                defaults.features(), defaults.i18n()
        );
    }

    /** 验证管理端分区静态文件与不存在文件回落 index.html。 */
    @Test
    void servesStaticFileAndSpaFallback() {
        StaticResourceHandler handler = new StaticResourceHandler(config("all"), baseDir, Map.of());
        ResponseEntity<byte[]> asset = handler.resolve("/admin/assets/app.js");
        assertEquals(200, asset.getStatusCode().value());
        assertEquals("console.log('ok')", new String(asset.getBody(), StandardCharsets.UTF_8));
        assertEquals("nosniff", asset.getHeaders().getFirst("X-Content-Type-Options"));

        ResponseEntity<byte[]> fallback = handler.resolve("/admin/dashboard/records");
        assertEquals(200, fallback.getStatusCode().value());
        assertEquals("<html>admin-home</html>", new String(fallback.getBody(), StandardCharsets.UTF_8));
    }

    /** 验证上级目录、绝对路径与空字节均被拦截，无法读取静态根目录之外的内容。 */
    @Test
    void rejectsPathTraversalAbsolutePathAndNullByte() {
        StaticResourceHandler handler = new StaticResourceHandler(config("separated"), baseDir, Map.of());
        for (String path : new String[]{
                "/../secret.txt",
                "/assets/../../secret.txt",
                "/%2e%2e/secret.txt",
                "/C:/secret.txt",
                "/assets/\0app.js"
        }) {
            assertTrue(StaticResourceHandler.isUnsafeRelativePath(path.substring(1)), path);
            ResponseEntity<byte[]> response = handler.resolve(path);
            assertEquals(404, response.getStatusCode().value(), path);
            String body = new String(response.getBody(), StandardCharsets.UTF_8);
            assertFalse(body.contains("TOP_SECRET_OUTSIDE"), path);
            assertTrue(body.contains("请求的内容不存在"), path);
        }
    }

    /** 验证未匹配的接口路径一律返回业务 404，且不回落页面。 */
    @Test
    void unmatchedApiPathReturnsBusinessNotFound() throws Exception {
        StaticResourceHandler handler = new StaticResourceHandler(config("separated"), baseDir, Map.of());
        MockMvc mockMvc = MockMvcBuilders.standaloneSetup(new EmptyController())
                .setControllerAdvice(new ApiExceptionHandler())
                .addInterceptors(handler)
                .build();
        mockMvc.perform(get("/api/unknown?secret=TOP_SECRET_QUERY"))
                .andExpect(status().isNotFound())
                .andExpect(jsonPath("$.message").value(ApiExceptionHandler.NOT_FOUND_MESSAGE))
                .andExpect(jsonPath("$.status").value(404));
    }

    /** 验证单实例根页始终渲染三端身份选择页，且三套静态分区均可进入。 */
    @Test
    void rootRendersChoosePageAndServesThreePartitions() {
        StaticResourceHandler handler = new StaticResourceHandler(config("all"), baseDir, Map.of());
        String root = new String(handler.resolve("/").getBody(), StandardCharsets.UTF_8);
        String choose = new String(handler.resolve("/choose").getBody(), StandardCharsets.UTF_8);
        assertTrue(root.contains("请选择登录身份"));
        assertTrue(root.contains("管理员不支持注册"));
        assertTrue(root.contains("/admin/"));
        assertTrue(root.contains("/teacher/"));
        assertTrue(root.contains("/student/"));
        assertEquals(root, choose);

        assertEquals("<html>teacher-home</html>",
                new String(handler.resolve("/teacher/").getBody(), StandardCharsets.UTF_8));
        assertEquals("<html>student-home</html>",
                new String(handler.resolve("/student/").getBody(), StandardCharsets.UTF_8));
        assertEquals("<html>admin-home</html>",
                new String(handler.resolve("/admin/").getBody(), StandardCharsets.UTF_8));

        // 即使配置写成 separated，单实例也固定按 all 提供三端入口。
        StaticResourceHandler forced = new StaticResourceHandler(config("separated"), baseDir, Map.of());
        String forcedRoot = new String(forced.resolve("/").getBody(), StandardCharsets.UTF_8);
        assertTrue(forcedRoot.contains("请选择登录身份"));
        assertEquals(200, forced.resolve("/teacher/").getStatusCode().value());
        assertEquals(200, forced.resolve("/student/").getStatusCode().value());
    }

    /** 验证身份选择页所有动态文案都经过 HTML 转义。 */
    @Test
    void choosePageEscapesDynamicText() {
        Map<String, String> hostile = Map.of(
                "portal.brand_name", "<script>alert('brand')</script>",
                "portal.choose_identity", "<img src=x onerror=\"evil()\">",
                "portal.choose_login_hint", "请输入<b>账号</b> & 密码",
                "portal.role_admin", "<svg onload=evil()>",
                "portal.admin_no_register", "' onmouseover='evil()"
        );
        String html = StaticResourceHandler.renderChoosePage(true, hostile);
        assertFalse(html.contains("<script>"));
        assertFalse(html.contains("<img "));
        assertFalse(html.contains("<svg "));
        assertFalse(html.contains("<b>"));
        assertFalse(html.contains("onerror=\"evil()\""));
        assertTrue(html.contains("&lt;script&gt;alert(&#39;brand&#39;)&lt;/script&gt;"));
        assertTrue(html.contains("&lt;img src=x onerror=&quot;evil()&quot;&gt;"));
        assertTrue(html.contains("&amp;"));
        assertTrue(html.contains("&#39; onmouseover=&#39;evil()"));
    }

    /** 仅用于提供空控制器以承载拦截器测试。 */
    @RestController
    static class EmptyController {}
}
