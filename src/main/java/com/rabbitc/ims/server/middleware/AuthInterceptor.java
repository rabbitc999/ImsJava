package com.rabbitc.ims.server.middleware;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.core.service.AuthService;
import com.rabbitc.ims.core.service.PortalAuthService;
import com.rabbitc.ims.security.PermissionSnapshot;
import com.rabbitc.ims.security.PortalTokenService;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 三端认证拦截器：管理端与用户侧按令牌侧别与入口隔离，每次请求从库重建权限快照。
 *
 * <p>单实例固定三端合并装配，三类接口 {@code /api/**}、{@code /api/teacher/**}、
 * {@code /api/student/**} 同时挂载；管理端令牌仅允许访问 {@code /api/**}（不含用户侧路径），
 * 用户侧令牌必须携带匹配入口的 {@code side: portal} 与 {@code entry: teacher|student}，
 * 跨侧别或跨入口一律 401。未匹配的接口路径交给静态装配层返回业务 404。认证结果写入请求属性
 * {@link #ATTRIBUTE} 与 {@link #PORTAL_ATTRIBUTE}，供 Controller 读取。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE + 10)
public class AuthInterceptor implements HandlerInterceptor, WebMvcConfigurer {

    /** 管理端登录用户快照的请求属性名。 */
    public static final String ATTRIBUTE = "ims.auth";
    /** 用户侧登录身份快照的请求属性名。 */
    public static final String PORTAL_ATTRIBUTE = "ims.portal";
    /** 用户侧公开路径：登录、首次设密、邮箱验证码与找回密码等。 */
    private static final Set<String> PORTAL_PUBLIC_PATHS = Set.of(
        "/api/teacher/health", "/api/teacher/strings", "/api/teacher/i18n/locales",
        "/api/teacher/auth/login", "/api/teacher/auth/first-password",
        "/api/teacher/auth/email/code", "/api/teacher/auth/email/verify",
        "/api/teacher/auth/password/reset", "/api/teacher/auth/sms/code", "/api/teacher/auth/sms/verify",
        "/api/student/health", "/api/student/strings", "/api/student/i18n/locales",
        "/api/student/auth/login", "/api/student/auth/first-password", "/api/student/auth/register",
        "/api/student/auth/email/code", "/api/student/auth/email/verify",
        "/api/student/auth/password/reset", "/api/student/auth/sms/code", "/api/student/auth/sms/verify"
    );

    /** 认证服务。 */
    private final AuthService auth;
    /** 用户侧认证服务。 */
    private final PortalAuthService portalAuth;
    /** JSON 序列化器，用于直接写出错误体。 */
    private final ObjectMapper mapper;

    /** 兼容仅装配管理端的构造方式。 */
    public AuthInterceptor(AuthService auth, ObjectMapper mapper) {
        this(auth, null, mapper);
    }

    /**
     * 按完整依赖构造三端认证拦截器。
     *
     * @param auth 管理端认证服务
     * @param portalAuth 用户侧认证服务
     * @param mapper JSON 序列化器
     */
    @Autowired
    public AuthInterceptor(AuthService auth, PortalAuthService portalAuth, ObjectMapper mapper) {
        this.auth = auth;
        this.portalAuth = portalAuth;
        this.mapper = mapper;
    }

    /** 注册管理端与用户侧接口拦截规则，排除公开路径。 */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this)
                .addPathPatterns("/api/**")
                .excludePathPatterns(
                        "/api/health",
                        "/api/auth/login",
                        "/api/strings",
                        "/api/i18n/locales",
                        "/api/brand",
                        "/api/ai/module",
                        "/api/teacher/**",
                        "/api/student/**",
                        "/api/pay/**",
                        "/api/v1/**",
                        "/api/files/*/raw"
                );
        registry.addInterceptor(this)
                .addPathPatterns("/api/teacher/**", "/api/student/**");
    }

    /** 校验当前侧别令牌并写入权限快照；失败时直接输出统一业务错误体。 */
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler)
            throws IOException {
        String path = requestPath(request);
        boolean portalPath = path.startsWith("/api/teacher/") || path.startsWith("/api/student/");
        // ---- 段落：未匹配接口放行至静态装配层返回业务 404 ----
        if ((path.equals("/api") || path.startsWith("/api/")) && !(handler instanceof HandlerMethod)) {
            // 未匹配的接口路径交给静态托管层返回业务 404，不先拦截成 401。
            return true;
        }
        try {
            if (portalPath) {
                if (PORTAL_PUBLIC_PATHS.contains(path)) {
                    return true;
                }
                String entry = path.startsWith("/api/teacher/")
                    ? PortalTokenService.PORTAL_TEACHER : PortalTokenService.PORTAL_STUDENT;
                PortalAuthService.PortalUser user = requirePortalAuth().authenticate(
                    request.getHeader("Authorization"), entry);
                request.setAttribute(PORTAL_ATTRIBUTE, user);
                return true;
            }
            PermissionSnapshot snapshot = auth.authenticate(request.getHeader("Authorization"));
            request.setAttribute(ATTRIBUTE, snapshot);
            return true;
        } catch (ApiError error) {
            writeError(response, error.status(), error.getMessage());
            return false;
        }
    }

    /** 取用户侧认证服务，未装配时返回 500 业务错误。 */
    private PortalAuthService requirePortalAuth() {
        if (portalAuth == null) {
            throw ApiError.internal("用户侧服务暂不可用");
        }
        return portalAuth;
    }

    /** 写出固定形状的业务错误响应，不泄露技术细节。 */
    private void writeError(HttpServletResponse response, int status, String message) throws IOException {
        response.setStatus(status);
        response.setContentType("application/json;charset=UTF-8");
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("message", message);
        body.put("status", status);
        response.getOutputStream().write(mapper.writeValueAsBytes(body));
    }

    /** 取 Servlet 请求中的规范化路径，兼容上下文前缀。 */
    private static String requestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        if (context != null && !context.isEmpty() && uri.startsWith(context)) {
            uri = uri.substring(context.length());
        }
        return uri.toLowerCase(Locale.ROOT);
    }

    /** 读取当前管理端登录用户快照。 */
    public static PermissionSnapshot current(HttpServletRequest request) {
        Object value = request.getAttribute(ATTRIBUTE);
        if (value instanceof PermissionSnapshot snapshot) {
            return snapshot;
        }
        throw ApiError.unauthorized("登录状态已失效，请重新登录");
    }

    /** 读取当前用户侧登录身份快照，未认证时抛出 401。 */
    public static PortalAuthService.PortalUser currentPortal(HttpServletRequest request) {
        Object value = request.getAttribute(PORTAL_ATTRIBUTE);
        if (value instanceof PortalAuthService.PortalUser user) {
            return user;
        }
        throw ApiError.unauthorized("登录状态已失效，请重新登录");
    }
}
