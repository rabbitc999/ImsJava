package com.rabbitc.ims.server.controller;

import com.rabbitc.ims.core.service.AuthService;
import com.rabbitc.ims.server.middleware.AuthInterceptor;
import com.rabbitc.ims.security.PermissionSnapshot;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 管理端认证接口：登录、当前用户、修改密码、退出登录与健康检查。
 *
 * <p>路径与响应形状与现网一致；除登录与健康检查外均需管理端令牌，
 * 权限在拦截器中从库重建。
 */
@RestController
@RequestMapping("/api")
public class AuthController {

    /** 认证服务。 */
    private final AuthService auth;

    /**
     * 构造认证控制器。
     *
     * @param auth 认证服务
     */
    public AuthController(AuthService auth) {
        this.auth = auth;
    }

    /** GET /api/health：免认证存活探针，恒返回 200。 */
    @GetMapping("/health")
    public Map<String, Object> health() {
        return Map.of("status", "ok");
    }

    /**
     * POST /api/auth/login：账号密码登录，返回令牌与权限快照。
     *
     * @param body 登录请求体
     * @return 令牌与用户快照
     */
    @PostMapping("/auth/login")
    public Map<String, Object> login(@RequestBody(required = false) Map<String, Object> body) {
        String username = text(body, "username");
        String password = text(body, "password");
        AuthService.AuthResult result = auth.login(username, password);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("token", result.token());
        out.put("user", result.user());
        return out;
    }

    /** GET /api/auth/me：读取当前登录用户快照。 */
    @GetMapping("/auth/me")
    public AuthService.LoginUserView me(HttpServletRequest request) {
        PermissionSnapshot snapshot = AuthInterceptor.current(request);
        return auth.viewOf(snapshot.uid());
    }

    /**
     * POST /api/auth/password：修改自己的密码，成功后返回新令牌。
     *
     * @param request 当前请求
     * @param body 修改密码请求体
     * @return 新令牌
     */
    @PostMapping("/auth/password")
    public Map<String, Object> password(HttpServletRequest request,
                                        @RequestBody(required = false) Map<String, Object> body) {
        PermissionSnapshot snapshot = AuthInterceptor.current(request);
        String token = auth.changePassword(snapshot, text(body, "oldPassword"), text(body, "newPassword"));
        return Map.of("token", token);
    }

    /** POST /api/auth/logout：注销当前登录态，递增令牌版本作废旧令牌。 */
    @PostMapping("/auth/logout")
    public Map<String, Object> logout(HttpServletRequest request) {
        auth.logout(AuthInterceptor.current(request));
        return Map.of("ok", true);
    }

    /** 从请求体读取字符串字段，缺失时返回空串。 */
    private static String text(Map<String, Object> body, String key) {
        if (body == null || body.get(key) == null) {
            return "";
        }
        return String.valueOf(body.get(key));
    }
}
