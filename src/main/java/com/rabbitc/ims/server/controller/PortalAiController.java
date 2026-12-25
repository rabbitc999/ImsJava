package com.rabbitc.ims.server.controller;

import com.rabbitc.ims.core.service.AiPortalAuthService;
import com.rabbitc.ims.core.service.PaymentService;
import com.rabbitc.ims.core.service.PortalAiService;
import com.rabbitc.ims.server.middleware.AuthInterceptor;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 用户侧独立智能助手接口：教师端与学生端各自挂载状态、对话、历史与重置入口。
 *
 * <p>使用与管理端完全独立的提示词、会话、只读能力集合与审计空间；涉及密码、邮箱换绑、
 * 支付与退款时仅引导用户走本人验证流程，助手不代为执行。
 */
@RestController
public class PortalAiController {

    /** 用户侧智能助手服务。 */
    private final PortalAiService portalAi;
    /** 用户侧身份核验服务。 */
    private final AiPortalAuthService portalAuth;

    /**
     * 构造用户侧智能助手控制器。
     *
     * @param portalAi 用户侧智能助手服务
     * @param portalAuth 用户侧身份核验服务
     */
    public PortalAiController(PortalAiService portalAi, AiPortalAuthService portalAuth) {
        this.portalAi = portalAi;
        this.portalAuth = portalAuth;
    }

    /**
     * GET /api/student/ai/status 与 GET /api/teacher/ai/status：开放状态与可见能力。
     *
     * @param request 当前请求
     * @return 状态与能力清单
     */
    @GetMapping({"/api/student/ai/status", "/api/teacher/ai/status"})
    public Map<String, Object> status(HttpServletRequest request) {
        return portalAi.status(identity(request));
    }

    /**
     * POST /api/student/ai/chat 与 POST /api/teacher/ai/chat：只读问答与本人信息查询。
     *
     * @param request 当前请求
     * @param body 对话请求体
     * @return 回复与过程记录
     */
    @PostMapping({"/api/student/ai/chat", "/api/teacher/ai/chat"})
    public Map<String, Object> chat(HttpServletRequest request,
                                    @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> safe = body == null ? Map.of() : body;
        Object allowTools = safe.get("allowTools");
        PortalAiService.PortalChatRequest req = new PortalAiService.PortalChatRequest(
                str(safe.get("message")),
                str(safe.get("conversationId")),
                allowTools instanceof Boolean flag ? flag : Boolean.TRUE
        );
        return portalAi.chat(identity(request), req, clientIp(request));
    }

    /**
     * GET /api/student/ai/history 与 GET /api/teacher/ai/history：当前账号的对话历史与摘要。
     *
     * @param request 当前请求
     * @return 对话历史
     */
    @GetMapping({"/api/student/ai/history", "/api/teacher/ai/history"})
    public Map<String, Object> history(HttpServletRequest request) {
        return portalAi.history(identity(request));
    }

    /**
     * POST /api/student/ai/reset 与 POST /api/teacher/ai/reset：清空本入口当前账号的对话上下文。
     *
     * @param request 当前请求
     * @return 重置结果
     */
    @PostMapping({"/api/student/ai/reset", "/api/teacher/ai/reset"})
    public Map<String, Object> reset(HttpServletRequest request) {
        portalAi.reset(identity(request));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        return out;
    }

    // ---- 身份与审计辅助 ----

    /** 按请求路径重建当前入口的用户侧身份，并校验令牌侧别与失效版本。 */
    private AiPortalAuthService.PortalIdentity identity(HttpServletRequest request) {
        AuthInterceptor.currentPortal(request);
        String portal = request.getRequestURI().startsWith("/api/teacher/")
                ? AiPortalAuthService.PORTAL_TEACHER : AiPortalAuthService.PORTAL_STUDENT;
        return portalAuth.authenticate(request.getHeader(HttpHeaders.AUTHORIZATION), portal);
    }

    /** 读取来源地址，仅用于审计。 */
    private static String clientIp(HttpServletRequest request) {
        return PaymentService.clientIp(request.getHeader("X-Forwarded-For"), request.getRemoteAddr());
    }

    /** 安全读取文本字段。 */
    private static String str(Object raw) {
        return raw == null ? "" : String.valueOf(raw).trim();
    }
}
