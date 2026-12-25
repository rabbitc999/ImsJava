package com.rabbitc.ims.server.controller;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.core.service.AuthService;
import com.rabbitc.ims.core.service.BotService;
import com.rabbitc.ims.core.service.PaymentService;
import com.rabbitc.ims.security.PermissionSnapshot;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 机器人通道与外部客户端接口：兼容协议对话、模型列表、渠道入站与通道运维。
 *
 * <p>管理端入口与页面智能助手共用同一业务身份与权限快照，不额外开一套权限体系；
 * 渠道入站按消息签名与用户绑定校验，仅超级管理员可查看出站补投与双跑统计。
 */
@RestController
public class BotController {

    /** 机器人通道服务。 */
    private final BotService bot;
    /** 管理端认证服务。 */
    private final AuthService auth;

    /**
     * 构造机器人通道控制器。
     *
     * @param bot 机器人通道服务
     * @param auth 管理端认证服务
     */
    public BotController(BotService bot, AuthService auth) {
        this.bot = bot;
        this.auth = auth;
    }

    /**
     * POST /api/v1/chat/completions：兼容协议对话，支持流式与非流式。
     *
     * @param request 当前请求
     * @param body 对话请求体
     * @return 非流式回复对象或流式事件行
     */
    @PostMapping("/api/v1/chat/completions")
    public ResponseEntity<?> completions(HttpServletRequest request,
                                         @RequestBody(required = false) Map<String, Object> body) {
        PermissionSnapshot user = authenticate(request);
        Map<String, Object> safe = body == null ? Map.of() : body;
        if (Boolean.TRUE.equals(safe.get("stream"))) {
            List<String> lines = bot.completionsStream(user, safe, clientIp(request));
            HttpHeaders headers = new HttpHeaders();
            headers.set(HttpHeaders.CONTENT_TYPE, "text/event-stream; charset=UTF-8");
            headers.set(HttpHeaders.CACHE_CONTROL, "no-cache");
            return new ResponseEntity<>(String.join("\n\n", lines) + "\n\n", headers,
                    org.springframework.http.HttpStatus.OK);
        }
        return ResponseEntity.ok(bot.completions(user, safe, clientIp(request)));
    }

    /**
     * GET /api/v1/models：兼容协议模型列表，按当前用户可见范围返回。
     *
     * @param request 当前请求
     * @return 模型列表
     */
    @GetMapping("/api/v1/models")
    public Map<String, Object> models(HttpServletRequest request) {
        return bot.models(authenticate(request));
    }

    /**
     * POST /api/v1/channels/{channel}/inbound：外部渠道消息入站，免管理端登录。
     *
     * @param channel 渠道名称
     * @param request 当前请求
     * @param body 入站消息体
     * @return 入站处理结果
     */
    @PostMapping("/api/v1/channels/{channel}/inbound")
    public Map<String, Object> inbound(@PathVariable("channel") String channel,
                                       HttpServletRequest request,
                                       @RequestBody(required = false) Map<String, Object> body) {
        return bot.inbound(channel, body == null ? Map.of() : body, clientIp(request));
    }

    /**
     * POST /api/v1/system/outbox/flush：手动触发出站消息队列补投。
     *
     * @param request 当前请求
     * @return 成功投递条数
     */
    @PostMapping("/api/v1/system/outbox/flush")
    public Map<String, Object> flushOutbox(HttpServletRequest request) {
        requireSuperAdmin(authenticate(request));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("sent", bot.flushOutbox());
        return out;
    }

    /**
     * GET /api/v1/system/diff-stats：读取同库双跑灰度比对统计。
     *
     * @param request 当前请求
     * @return 累计总数、一致数与差异数
     */
    @GetMapping("/api/v1/system/diff-stats")
    public Map<String, Object> diffStats(HttpServletRequest request) {
        requireSuperAdmin(authenticate(request));
        return bot.diffStats();
    }

    // ---- 身份与审计辅助 ----

    /** 按管理端令牌从库重建权限快照。 */
    private PermissionSnapshot authenticate(HttpServletRequest request) {
        return auth.authenticate(request.getHeader(HttpHeaders.AUTHORIZATION));
    }

    /** 仅超级管理员可查看通道运维信息。 */
    private static void requireSuperAdmin(PermissionSnapshot user) {
        if (!user.isAdminSide() || user.level() < com.rabbitc.ims.common.meta.ModelPermission.SUPER_ADMIN) {
            throw ApiError.forbidden("没有查看通道运行信息的权限");
        }
    }

    /** 读取来源地址，仅用于审计。 */
    private static String clientIp(HttpServletRequest request) {
        return PaymentService.clientIp(request.getHeader("X-Forwarded-For"), request.getRemoteAddr());
    }
}
