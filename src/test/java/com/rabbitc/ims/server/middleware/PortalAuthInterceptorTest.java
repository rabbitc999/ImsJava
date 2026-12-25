package com.rabbitc.ims.server.middleware;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.core.model.ModelCatalog;
import com.rabbitc.ims.core.service.AuthService;
import com.rabbitc.ims.core.service.PortalAuthService;
import com.rabbitc.ims.db.query.ModelRegistry;
import com.rabbitc.ims.security.DataScope;
import com.rabbitc.ims.security.PermissionSnapshot;
import com.rabbitc.ims.security.PortalTokenService;
import com.rabbitc.ims.security.TokenService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.Set;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/** 验证三端令牌侧别、入口隔离与装配模式下的接口可见性。 */
class PortalAuthInterceptorTest {

    /** 测试签名密钥，仅用于本地隔离测试。 */
    private static final String SECRET = "interceptor-local-test-secret";

    /** 令牌服务。 */
    private TokenService tokens;
    /** 管理端令牌。 */
    private String adminToken;
    /** 教师端令牌。 */
    private String teacherToken;
    /** 学生端令牌。 */
    private String studentToken;

    /** 构造测试令牌与简化身份服务。 */
    @BeforeEach
    void setUp() {
        tokens = new TokenService(SECRET, 12);
        adminToken = tokens.issue("admin-1", 0);
        teacherToken = tokens.issuePortal("teacher-1", 0, "teacher");
        studentToken = tokens.issuePortal("student-1", 0, "student");
    }

    /** 构造单实例三端认证拦截器与 MockMvc。 */
    private MockMvc mockMvc() {
        ModelRegistry registry = new ModelRegistry(ModelCatalog.all(), true);
        AuthService auth = new AuthService(null, tokens, registry) {
            @Override
            public PermissionSnapshot authenticate(String header) {
                PortalTokenService portalTokens = new PortalTokenService(tokens);
                TokenService.Claims claims = portalTokens.verifyAdmin(
                    PortalTokenService.bearer(header));
                return new PermissionSnapshot(claims.uid(), 4, claims.ver(),
                    "admin", null, Set.of(), Set.of(), DataScope.ALL, null);
            }
        };
        PortalAuthService portalAuth = new PortalAuthService(null, registry, tokens, true, "123456") {
            @Override
            public PortalUser authenticate(String header, String portal) {
                PortalTokenService portalTokens = new PortalTokenService(tokens);
                TokenService.Claims claims = portalTokens.verifyPortal(
                    PortalTokenService.bearer(header), portal);
                String entry = "teacher".equals(portal) ? "teacher" : "student";
                return new PortalUser(claims.uid(), "account", "测试", "男", null,
                    "ACTIVE", entry, Set.of(entry + ":profile:view"), 0, "profile-1", "dept-1");
            }
        };
        AuthInterceptor interceptor = new AuthInterceptor(auth, portalAuth, new ObjectMapper());
        return MockMvcBuilders.standaloneSetup(new ProbeController())
                .setControllerAdvice(new ApiExceptionHandler())
                .addInterceptors(interceptor)
                .build();
    }

    /** 验证单实例同时挂载三类接口，且管理端与用户侧令牌按侧别严格隔离。 */
    @Test
    void singleInstanceEnforcesSideAndEntryIsolation() throws Exception {
        MockMvc mvc = mockMvc();
        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isOk());
        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + teacherToken))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/auth/me").header("Authorization", "Bearer " + studentToken))
                .andExpect(status().isUnauthorized());

        mvc.perform(post("/api/teacher/auth/login"))
                .andExpect(status().isOk());
        mvc.perform(get("/api/teacher/auth/me").header("Authorization", "Bearer " + teacherToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.portal").value("teacher"));
        mvc.perform(get("/api/teacher/auth/me").header("Authorization", "Bearer " + studentToken))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/teacher/auth/me").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/teacher/auth/me"))
                .andExpect(status().isUnauthorized());

        mvc.perform(get("/api/student/auth/me").header("Authorization", "Bearer " + studentToken))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.portal").value("student"));
        mvc.perform(get("/api/student/auth/me").header("Authorization", "Bearer " + teacherToken))
                .andExpect(status().isUnauthorized());
        mvc.perform(get("/api/student/auth/me").header("Authorization", "Bearer " + adminToken))
                .andExpect(status().isUnauthorized());
    }

    /** 仅用于承载拦截器路径的探针控制器。 */
    @RestController
    static class ProbeController {

        /** 管理端身份探针。 */
        @GetMapping("/api/auth/me")
        public String adminMe() {
            return "admin";
        }

        /** 教师端身份探针。 */
        @GetMapping("/api/teacher/auth/me")
        public com.rabbitc.ims.core.service.PortalAuthService.PortalUser teacherMe(
                jakarta.servlet.http.HttpServletRequest request) {
            return AuthInterceptor.currentPortal(request);
        }

        /** 学生端身份探针。 */
        @GetMapping("/api/student/auth/me")
        public com.rabbitc.ims.core.service.PortalAuthService.PortalUser studentMe(
                jakarta.servlet.http.HttpServletRequest request) {
            return AuthInterceptor.currentPortal(request);
        }

        /** 教师端公开登录探针。 */
        @PostMapping("/api/teacher/auth/login")
        public String teacherLogin() {
            return "ok";
        }
    }
}
