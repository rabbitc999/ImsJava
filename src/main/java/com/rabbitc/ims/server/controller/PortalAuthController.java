package com.rabbitc.ims.server.controller;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.server.config.I18nService;
import com.rabbitc.ims.core.service.PortalAuthService;
import com.rabbitc.ims.server.config.AppConfig;
import com.rabbitc.ims.server.middleware.AuthInterceptor;
import com.rabbitc.ims.security.PermissionSnapshot;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 用户侧认证与管理端账号管理接口，按入口编号隔离教师端与学生端路由。
 *
 * <p>教师端与学生端各自装配独立路径树，路径后缀按入口编号隔离；管理端用户管理接口
 * 只挂在管理端路径下，并校验管理端身份与等级。所有响应均不含密码摘要与验证凭据。
 */
@RestController
public class PortalAuthController {

    /** 用户侧认证服务。 */
    private final PortalAuthService portalAuth;
    /** 字符串目录服务，供用户侧下发公开文案。 */
    private final I18nService i18n;
    /** 全局配置。 */
    private final AppConfig config;

    /**
     * 构造用户侧认证控制器。
     *
     * @param portalAuth 用户侧认证服务
     * @param i18n 字符串目录服务
     * @param config 全局配置
     */
    public PortalAuthController(PortalAuthService portalAuth, I18nService i18n, AppConfig config) {
        this.portalAuth = portalAuth;
        this.i18n = i18n;
        this.config = config;
    }

    // ---- 教师端认证接口 ----

    /** GET /api/teacher/health：教师端存活探针，免认证且仅返回固定状态。 */
    @GetMapping("/api/teacher/health")
    public Map<String, Object> teacherHealth() {
        return Map.of("status", "ok");
    }

    /** GET /api/teacher/strings：下发教师端公开文案目录。 */
    @GetMapping("/api/teacher/strings")
    public Map<String, String> teacherStrings(@RequestParam(value = "locale", required = false) String locale,
                                              @RequestParam(value = "lang", required = false) String lang) {
        return strings(locale, lang);
    }

    /** GET /api/teacher/i18n/locales：下发教师端多语言开关与可用语言列表。 */
    @GetMapping("/api/teacher/i18n/locales")
    public Map<String, Object> teacherLocales() {
        return locales();
    }

    /** POST /api/teacher/auth/login：教师端账号密码登录，免认证。 */
    @PostMapping("/api/teacher/auth/login")
    public Map<String, Object> teacherLogin(@RequestBody(required = false) Map<String, Object> body) {
        return loginJson(portalAuth.login(PortalAuthService.PORTAL_TEACHER,
            text(body, "account"), text(body, "password")));
    }

    /** POST /api/teacher/auth/first-password：教师端首次设置密码。 */
    @PostMapping("/api/teacher/auth/first-password")
    public Map<String, Object> teacherFirstPassword(HttpServletRequest request,
                                                    @RequestBody(required = false) Map<String, Object> body) {
        return firstPassword(PortalAuthService.PORTAL_TEACHER, request, body);
    }

    /** POST /api/teacher/auth/email/code：教师端发送邮箱验证码。 */
    @PostMapping("/api/teacher/auth/email/code")
    public Map<String, Object> teacherEmailCode(HttpServletRequest request,
                                                @RequestBody(required = false) Map<String, Object> body) {
        return emailCode(PortalAuthService.PORTAL_TEACHER, request, body);
    }

    /** POST /api/teacher/auth/email/verify：教师端校验邮箱验证码并签发一次性确认凭证。 */
    @PostMapping("/api/teacher/auth/email/verify")
    public Map<String, Object> teacherEmailVerify(HttpServletRequest request,
                                                  @RequestBody(required = false) Map<String, Object> body) {
        return emailVerify(PortalAuthService.PORTAL_TEACHER, request, body);
    }

    /** POST /api/teacher/auth/password：教师端已登录修改密码，需教师侧令牌。 */
    @PostMapping("/api/teacher/auth/password")
    public Map<String, Object> teacherPassword(HttpServletRequest request,
                                               @RequestBody(required = false) Map<String, Object> body) {
        return changePassword(PortalAuthService.PORTAL_TEACHER, request, body);
    }

    /** POST /api/teacher/auth/password/reset：教师端未登录找回密码。 */
    @PostMapping("/api/teacher/auth/password/reset")
    public Map<String, Object> teacherPasswordReset(HttpServletRequest request,
                                                    @RequestBody(required = false) Map<String, Object> body) {
        return resetPassword(PortalAuthService.PORTAL_TEACHER, request, body);
    }

    /** POST /api/teacher/auth/sms/code：教师端短信通道预留入口。 */
    @PostMapping("/api/teacher/auth/sms/code")
    public Map<String, Object> teacherSmsCode(HttpServletRequest request,
                                              @RequestBody(required = false) Map<String, Object> body) {
        return smsUnavailable(request);
    }

    /** POST /api/teacher/auth/sms/verify：教师端短信通道预留入口。 */
    @PostMapping("/api/teacher/auth/sms/verify")
    public Map<String, Object> teacherSmsVerify(HttpServletRequest request,
                                                @RequestBody(required = false) Map<String, Object> body) {
        return smsUnavailable(request);
    }

    /** GET /api/teacher/auth/me：读取当前教师端身份快照，需教师侧令牌。 */
    @GetMapping("/api/teacher/auth/me")
    public Map<String, Object> teacherMe(HttpServletRequest request) {
        return AuthInterceptor.currentPortal(request).view();
    }

    /** POST /api/teacher/auth/logout：注销当前教师端登录态，需教师侧令牌。 */
    @PostMapping("/api/teacher/auth/logout")
    public Map<String, Object> teacherLogout(HttpServletRequest request) {
        return logout(PortalAuthService.PORTAL_TEACHER, request);
    }

    // ---- 学生端认证接口 ----

    /** GET /api/student/health：学生端存活探针，免认证且仅返回固定状态。 */
    @GetMapping("/api/student/health")
    public Map<String, Object> studentHealth() {
        return Map.of("status", "ok");
    }

    /** GET /api/student/strings：下发学生端公开文案目录。 */
    @GetMapping("/api/student/strings")
    public Map<String, String> studentStrings(@RequestParam(value = "locale", required = false) String locale,
                                              @RequestParam(value = "lang", required = false) String lang) {
        return strings(locale, lang);
    }

    /** GET /api/student/i18n/locales：下发学生端多语言开关与可用语言列表。 */
    @GetMapping("/api/student/i18n/locales")
    public Map<String, Object> studentLocales() {
        return locales();
    }

    /** POST /api/student/auth/login：学生端账号密码登录，免认证。 */
    @PostMapping("/api/student/auth/login")
    public Map<String, Object> studentLogin(@RequestBody(required = false) Map<String, Object> body) {
        return loginJson(portalAuth.login(PortalAuthService.PORTAL_STUDENT,
            text(body, "account"), text(body, "password")));
    }

    /** POST /api/student/auth/first-password：学生端首次设置密码。 */
    @PostMapping("/api/student/auth/first-password")
    public Map<String, Object> studentFirstPassword(HttpServletRequest request,
                                                    @RequestBody(required = false) Map<String, Object> body) {
        return firstPassword(PortalAuthService.PORTAL_STUDENT, request, body);
    }

    /** POST /api/student/auth/register：学生端自助注册，免认证，需邮箱验证码或确认凭证。 */
    @PostMapping("/api/student/auth/register")
    public Map<String, Object> studentRegister(HttpServletRequest request,
                                               @RequestBody(required = false) Map<String, Object> body) {
        String email = text(body, "email").trim();
        String confirm = text(body, "confirmToken");
        if (confirm.isBlank()) {
            confirm = portalAuth.verifyEmailCode(PortalAuthService.PORTAL_STUDENT,
                PortalAuthService.VerifyPurpose.REGISTER, email, text(body, "code"), null, clientIp(request));
        }
        PortalAuthService.LoginOutcome outcome = portalAuth.register(
            PortalAuthService.PORTAL_STUDENT,
            text(body, "account"), text(body, "password"), text(body, "name"),
            text(body, "gender"), intOrNull(body, "cohort"), email, confirm, clientIp(request)
        );
        return loginJson(outcome);
    }

    /** POST /api/student/auth/email/code：学生端发送邮箱验证码。 */
    @PostMapping("/api/student/auth/email/code")
    public Map<String, Object> studentEmailCode(HttpServletRequest request,
                                                @RequestBody(required = false) Map<String, Object> body) {
        return emailCode(PortalAuthService.PORTAL_STUDENT, request, body);
    }

    /** POST /api/student/auth/email/verify：学生端校验邮箱验证码并签发一次性确认凭证。 */
    @PostMapping("/api/student/auth/email/verify")
    public Map<String, Object> studentEmailVerify(HttpServletRequest request,
                                                  @RequestBody(required = false) Map<String, Object> body) {
        return emailVerify(PortalAuthService.PORTAL_STUDENT, request, body);
    }

    /** POST /api/student/auth/email/change：学生端换绑邮箱，需学生侧令牌。 */
    @PostMapping("/api/student/auth/email/change")
    public Map<String, Object> studentEmailChange(HttpServletRequest request,
                                                  @RequestBody(required = false) Map<String, Object> body) {
        PortalAuthService.PortalUser user = AuthInterceptor.currentPortal(request);
        String ip = clientIp(request);
        String unbind = text(body, "confirmUnbindToken");
        if (unbind.isBlank()) {
            unbind = portalAuth.confirmForCurrentUser(PortalAuthService.PORTAL_STUDENT, user.id(),
                PortalAuthService.VerifyPurpose.CHANGE_EMAIL_UNBIND, text(body, "oldCode"), ip);
        }
        String bind = text(body, "confirmBindToken");
        if (bind.isBlank()) {
            String newEmail = text(body, "newEmail").trim();
            bind = portalAuth.verifyEmailCode(PortalAuthService.PORTAL_STUDENT,
                PortalAuthService.VerifyPurpose.CHANGE_EMAIL_BIND, newEmail,
                text(body, "newCode"), user.id(), ip);
        }
        return loginJson(portalAuth.changeEmail(PortalAuthService.PORTAL_STUDENT, user, unbind, bind, ip));
    }

    /** POST /api/student/auth/password：学生端已登录修改密码，需学生侧令牌。 */
    @PostMapping("/api/student/auth/password")
    public Map<String, Object> studentPassword(HttpServletRequest request,
                                               @RequestBody(required = false) Map<String, Object> body) {
        return changePassword(PortalAuthService.PORTAL_STUDENT, request, body);
    }

    /** POST /api/student/auth/password/reset：学生端未登录找回密码。 */
    @PostMapping("/api/student/auth/password/reset")
    public Map<String, Object> studentPasswordReset(HttpServletRequest request,
                                                    @RequestBody(required = false) Map<String, Object> body) {
        return resetPassword(PortalAuthService.PORTAL_STUDENT, request, body);
    }

    /** POST /api/student/auth/sms/code：学生端短信通道预留入口。 */
    @PostMapping("/api/student/auth/sms/code")
    public Map<String, Object> studentSmsCode(HttpServletRequest request,
                                              @RequestBody(required = false) Map<String, Object> body) {
        return smsUnavailable(request);
    }

    /** POST /api/student/auth/sms/verify：学生端短信通道预留入口。 */
    @PostMapping("/api/student/auth/sms/verify")
    public Map<String, Object> studentSmsVerify(HttpServletRequest request,
                                                @RequestBody(required = false) Map<String, Object> body) {
        return smsUnavailable(request);
    }

    /** GET /api/student/auth/me：读取当前学生端身份快照，需学生侧令牌。 */
    @GetMapping("/api/student/auth/me")
    public Map<String, Object> studentMe(HttpServletRequest request) {
        return AuthInterceptor.currentPortal(request).view();
    }

    /** POST /api/student/auth/logout：注销当前学生端登录态，需学生侧令牌。 */
    @PostMapping("/api/student/auth/logout")
    public Map<String, Object> studentLogout(HttpServletRequest request) {
        return logout(PortalAuthService.PORTAL_STUDENT, request);
    }

    // ---- 管理端用户侧管理接口 ----

    /** GET /api/admin/portal-users：脱敏分页查询用户侧账号，仅管理端管理员可访问。 */
    @GetMapping("/api/admin/portal-users")
    public Map<String, Object> adminPortalUsers(HttpServletRequest request,
                                                @RequestParam Map<String, String> params) {
        requireAdmin(request);
        String portal = firstNonBlank(params.get("portal"));
        String keyword = firstNonBlank(params.get("keyword"), params.get("search"));
        String sort = firstNonBlank(params.get("sort"), params.get("sortBy"));
        String order = params.get("order");
        return portalAuth.adminListUsers(portal, keyword, sort, order, number(params.get("page"), 1),
            number(params.get("size"), 20));
    }

    /** GET /api/admin/portal-users/{id}：读取用户侧账号脱敏详情。 */
    @GetMapping("/api/admin/portal-users/{id}")
    public Map<String, Object> adminPortalUser(HttpServletRequest request, @PathVariable("id") String id) {
        requireAdmin(request);
        return portalAuth.adminGetUser(id);
    }

    /** PATCH /api/admin/portal-users/{id}/status：启停用户侧账号。 */
    @PatchMapping("/api/admin/portal-users/{id}/status")
    public Map<String, Object> adminSetPortalUserStatus(HttpServletRequest request,
                                                        @PathVariable("id") String id,
                                                        @RequestBody(required = false) Map<String, Object> body) {
        PermissionSnapshot admin = requireAdmin(request);
        return portalAuth.adminUpdateStatus(admin, id, text(body, "status"), clientIp(request));
    }

    /** POST /api/admin/portal-users/{id}/clear-password：清空用户侧账号密码，不能查看或代设密码。 */
    @PostMapping("/api/admin/portal-users/{id}/clear-password")
    public Map<String, Object> adminClearPortalPassword(HttpServletRequest request,
                                                        @PathVariable("id") String id) {
        PermissionSnapshot admin = requireAdmin(request);
        return portalAuth.adminClearPassword(admin, id, clientIp(request));
    }

    /** GET /api/admin/portals：列出用户侧入口定义。 */
    @GetMapping("/api/admin/portals")
    public List<Map<String, Object>> adminPortals(HttpServletRequest request) {
        requireAdmin(request);
        return portalAuth.adminListPortals();
    }

    /** POST /api/admin/portals：新建用户侧入口。 */
    @PostMapping("/api/admin/portals")
    public Map<String, Object> adminCreatePortal(HttpServletRequest request,
                                                 @RequestBody(required = false) Map<String, Object> body) {
        PermissionSnapshot admin = requireAdmin(request);
        return portalAuth.adminSavePortal(admin, null, body, clientIp(request));
    }

    /** GET /api/admin/email-settings：读取邮件通道配置，凭据脱敏展示。 */
    @GetMapping("/api/admin/email-settings")
    public Map<String, Object> adminEmailSettings(HttpServletRequest request) {
        requireAdmin(request);
        return portalAuth.adminEmailSettings();
    }

    /** PUT /api/admin/email-settings：保存邮件通道配置。 */
    @PutMapping("/api/admin/email-settings")
    public Map<String, Object> adminSaveEmailSettings(HttpServletRequest request,
                                                      @RequestBody(required = false) Map<String, Object> body) {
        PermissionSnapshot admin = requireAdmin(request);
        return portalAuth.adminSaveEmailSettings(admin, body, clientIp(request));
    }

    /** GET /api/admin/sms-settings：读取短信通道配置，通道预留。 */
    @GetMapping("/api/admin/sms-settings")
    public Map<String, Object> adminSmsSettings(HttpServletRequest request) {
        requireAdmin(request);
        return portalAuth.adminSmsSettings();
    }

    /** PUT /api/admin/sms-settings：保存短信通道配置，通道预留。 */
    @PutMapping("/api/admin/sms-settings")
    public Map<String, Object> adminSaveSmsSettings(HttpServletRequest request,
                                                   @RequestBody(required = false) Map<String, Object> body) {
        PermissionSnapshot admin = requireAdmin(request);
        return portalAuth.adminSaveSmsSettings(admin, body, clientIp(request));
    }

    // ---- 共用实现 ----

    /** 将登录成功或「需要首次设密」映射为统一响应体，绝不携带密码摘要。 */
    private static Map<String, Object> loginJson(PortalAuthService.LoginOutcome outcome) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (outcome instanceof PortalAuthService.Ready ready) {
            out.put("token", ready.token());
            out.put("user", ready.user().view());
        } else if (outcome instanceof PortalAuthService.NeedPasswordSetup setup) {
            out.put("needPasswordSetup", true);
            out.put("setupToken", setup.setupToken());
            out.put("message", setup.message());
        }
        return out;
    }

    /** 按入口执行首次设密；首次设密只填两次新密码，不要求邮箱与验证码。 */
    private Map<String, Object> firstPassword(String portal, HttpServletRequest request,
                                              Map<String, Object> body) {
        return loginJson(portalAuth.setupPassword(portal, text(body, "setupToken"),
            text(body, "email"), text(body, "code"), text(body, "confirmToken"),
            text(body, "newPassword"), clientIp(request)));
    }

    /** 按入口发送邮箱验证码，用途经枚举解析限定范围。 */
    private Map<String, Object> emailCode(String portal, HttpServletRequest request,
                                          Map<String, Object> body) {
        PortalAuthService.VerifyPurpose purpose = PortalAuthService.VerifyPurpose.parse(text(body, "purpose"));
        String uid = text(body, "uid");
        return portalAuth.sendEmailCode(portal, purpose, text(body, "email"),
            uid.isBlank() ? null : uid, clientIp(request));
    }

    /** 按入口校验邮箱验证码并签发一次性确认凭证。 */
    private Map<String, Object> emailVerify(String portal, HttpServletRequest request,
                                            Map<String, Object> body) {
        PortalAuthService.VerifyPurpose purpose = PortalAuthService.VerifyPurpose.parse(text(body, "purpose"));
        String uid = text(body, "uid");
        String token = portalAuth.verifyEmailCode(portal, purpose, text(body, "email"),
            text(body, "code"), uid.isBlank() ? null : uid, clientIp(request));
        return Map.of("confirmToken", token);
    }

    /** 按入口执行已登录改密，需同侧令牌。 */
    private Map<String, Object> changePassword(String portal, HttpServletRequest request,
                                               Map<String, Object> body) {
        PortalAuthService.PortalUser user = AuthInterceptor.currentPortal(request);
        String ip = clientIp(request);
        String confirm = text(body, "confirmToken");
        if (confirm.isBlank()) {
            confirm = portalAuth.confirmForCurrentUser(portal, user.id(),
                PortalAuthService.VerifyPurpose.CHANGE_PASSWORD, text(body, "code"), ip);
        }
        return loginJson(portalAuth.changePassword(portal, user,
            firstNonBlank(text(body, "currentPassword"), text(body, "oldPassword")),
            text(body, "newPassword"), confirm, ip));
    }

    /** 按入口执行未登录找回密码。 */
    private Map<String, Object> resetPassword(String portal, HttpServletRequest request,
                                              Map<String, Object> body) {
        String email = text(body, "email").trim();
        String confirm = text(body, "confirmToken");
        if (confirm.isBlank()) {
            confirm = portalAuth.verifyEmailCode(portal, PortalAuthService.VerifyPurpose.RESET_PASSWORD,
                email, text(body, "code"), null, clientIp(request));
        }
        return loginJson(portalAuth.resetPassword(portal, email, text(body, "newPassword"),
            confirm, clientIp(request)));
    }

    /** 注销当前入口登录。 */
    private Map<String, Object> logout(String portal, HttpServletRequest request) {
        portalAuth.logout(request.getHeader("Authorization"), portal, clientIp(request));
        return Map.of("ok", true);
    }

    /** 短信验证通道预留，统一返回业务不可用提示。 */
    private Map<String, Object> smsUnavailable(HttpServletRequest request) {
        portalAuth.smsUnavailable(clientIp(request));
        return Map.of();
    }

    /** 校验管理端身份与管理员等级，拒绝用户侧令牌。 */
    private PermissionSnapshot requireAdmin(HttpServletRequest request) {
        PermissionSnapshot admin = AuthInterceptor.current(request);
        if (!admin.isAdminLevel()) {
            throw ApiError.forbidden("没有管理用户侧账号的权限");
        }
        return admin;
    }

    /** 下发扁平化字符串目录，未启用多语言时固定返回默认语言包。 */
    private Map<String, String> strings(String locale, String lang) {
        if (!config.i18n().enabled()) {
            return i18n.strings(null);
        }
        return i18n.strings(locale != null && !locale.isBlank() ? locale : lang);
    }

    /** 下发多语言开关与可用语言列表。 */
    private Map<String, Object> locales() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", config.i18n().enabled());
        out.put("browserPersist", config.i18n().enabled() && i18n.browserPersist());
        out.put("defaultLocale", i18n.defaultLocale());
        out.put("current", i18n.defaultLocale());
        out.put("locales", i18n.locales());
        return out;
    }

    /** 取来源地址，缺失时记为短横线，不记录敏感请求头。 */
    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("x-forwarded-for");
        if (forwarded == null || forwarded.isBlank()) {
            return "-";
        }
        String first = forwarded.split(",", -1)[0].trim();
        return first.isEmpty() ? "-" : first;
    }

    /** 读取请求体字符串字段，缺失时返回空串。 */
    private static String text(Map<String, Object> body, String key) {
        if (body == null || body.get(key) == null) {
            return "";
        }
        return String.valueOf(body.get(key));
    }

    /** 读取请求体整数字段，缺失或非法时返回 null。 */
    private static Integer intOrNull(Map<String, Object> body, String key) {
        if (body == null || body.get(key) == null) {
            return null;
        }
        try {
            return Integer.valueOf(String.valueOf(body.get(key)).trim());
        } catch (NumberFormatException e) {
            throw ApiError.badRequest("届别格式不正确");
        }
    }

    /** 取第一个非空白文本，兼容字段别名。 */
    private static String firstNonBlank(String... values) {
        for (String value : values) {
            if (value != null && !value.isBlank()) {
                return value;
            }
        }
        return null;
    }

    /** 解析数值查询参数，非法时回落默认值。 */
    private static long number(String raw, long fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
