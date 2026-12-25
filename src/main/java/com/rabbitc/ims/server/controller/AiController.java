package com.rabbitc.ims.server.controller;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.core.service.AiService;
import com.rabbitc.ims.core.service.PaymentService;
import com.rabbitc.ims.core.service.PortalAiService;
import com.rabbitc.ims.security.PermissionSnapshot;
import com.rabbitc.ims.server.config.AppConfig;
import com.rabbitc.ims.server.middleware.AuthInterceptor;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 管理端智能助手接口：开放状态、模型配置、会话管理与对话流式输出。
 *
 * <p>所有对话与工具执行均按当前登录用户的权限快照执行；未配置真实对话引擎时
 * 除模块状态接口外统一降级为业务提示，不中断服务。
 */
@RestController
public class AiController {

    /** 管理端智能助手服务。 */
    private final AiService aiService;
    /** 用户侧智能助手服务。 */
    private final PortalAiService portalAiService;
    /** 全局运行配置。 */
    private final AppConfig config;

    /**
     * 构造智能助手控制器。
     *
     * @param aiService 管理端智能助手服务
     * @param portalAiService 用户侧智能助手服务
     * @param config 全局运行配置
     */
    public AiController(AiService aiService, PortalAiService portalAiService, AppConfig config) {
        this.aiService = aiService;
        this.portalAiService = portalAiService;
        this.config = config;
    }

    /** 下发部署开关、密钥与轮数上限，密钥不进入日志与响应。 */
    @PostConstruct
    public void init() {
        aiService.configure(config.ai().available(), config.auth().secret(), config.ai().maxToolRounds());
        portalAiService.configure(config.ai().available());
    }

    // ---- 模块状态与对话 ----

    /**
     * GET /api/ai/module：公开模块开关信息，无需登录。
     *
     * @return 模块开关与部署可用性
     */
    @GetMapping("/api/ai/module")
    public Map<String, Object> module() {
        return aiService.module();
    }

    /**
     * GET /api/ai/status：读取当前账号的助手状态。
     *
     * @param request 当前请求
     * @return 状态与可见模型信息
     */
    @GetMapping("/api/ai/status")
    public Map<String, Object> status(HttpServletRequest request) {
        return aiService.status(current(request));
    }

    /**
     * POST /api/ai/chat：一次性对话。
     *
     * @param request 当前请求
     * @param body 对话请求体
     * @return 回复、工具审计与可见能力清单
     */
    @PostMapping("/api/ai/chat")
    public Map<String, Object> chat(HttpServletRequest request,
                                    @RequestBody(required = false) Map<String, Object> body) {
        AiService.ChatResponse response = aiService.chat(current(request),
                chatRequest(body), clientIp(request));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("reply", response.reply());
        out.put("audit", response.audit());
        out.put("tools", response.tools());
        return out;
    }

    /**
     * POST /api/ai/chat/stream：按行输出业务事件的流式对话。
     *
     * @param request 当前请求
     * @param body 对话请求体
     * @return 逐行事件响应，不缓冲、不缓存
     */
    @PostMapping("/api/ai/chat/stream")
    public ResponseEntity<String> chatStream(HttpServletRequest request,
                                             @RequestBody(required = false) Map<String, Object> body) {
        aiService.requireUse(current(request));
        List<String> lines = aiService.chatStream(current(request), chatRequest(body), clientIp(request));
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.CONTENT_TYPE, "application/x-ndjson; charset=UTF-8");
        headers.set(HttpHeaders.CACHE_CONTROL, "no-cache");
        headers.set("x-accel-buffering", "no");
        return new ResponseEntity<>(String.join("\n", lines) + "\n", headers,
                org.springframework.http.HttpStatus.OK);
    }

    /**
     * POST /api/ai/cancel：取消当前用户名下运行中的对话任务。
     *
     * @param request 当前请求
     * @param body 含 runId 的请求体
     * @return 取消结果
     */
    @PostMapping("/api/ai/cancel")
    public Map<String, Object> cancel(HttpServletRequest request,
                                      @RequestBody(required = false) Map<String, Object> body) {
        aiService.cancel(current(request), str(body, "runId"));
        return ok();
    }

    // ---- 会话与历史 ----

    /**
     * GET /api/ai/conversations：列出当前用户的会话。
     *
     * @param request 当前请求
     * @return 会话列表
     */
    @GetMapping("/api/ai/conversations")
    public List<Map<String, Object>> conversations(HttpServletRequest request) {
        return aiService.conversations(current(request));
    }

    /**
     * POST /api/ai/conversations：新建当前用户的会话。
     *
     * @param request 当前请求
     * @return 新建会话信息
     */
    @PostMapping("/api/ai/conversations")
    public Map<String, Object> createConversation(HttpServletRequest request) {
        return aiService.createConversation(current(request));
    }

    /**
     * GET /api/ai/conversations/{id}：读取单个会话详情。
     *
     * @param request 当前请求
     * @param id 会话编号
     * @return 会话消息列表
     */
    @GetMapping("/api/ai/conversations/{id}")
    public List<Map<String, Object>> conversation(HttpServletRequest request, @PathVariable("id") String id) {
        return aiService.conversation(current(request), id);
    }

    /**
     * PUT /api/ai/conversations/{id}：重命名会话。
     *
     * @param request 当前请求
     * @param id 会话编号
     * @param body 含标题的请求体
     * @return 重命名结果
     */
    @PutMapping("/api/ai/conversations/{id}")
    public Map<String, Object> renameConversation(HttpServletRequest request,
                                                  @PathVariable("id") String id,
                                                  @RequestBody(required = false) Map<String, Object> body) {
        return aiService.renameConversation(current(request), id, str(body, "title"));
    }

    /**
     * DELETE /api/ai/conversations/{id}：删除当前用户自己的会话。
     *
     * @param request 当前请求
     * @param id 会话编号
     * @return 删除结果
     */
    @DeleteMapping("/api/ai/conversations/{id}")
    public Map<String, Object> deleteConversation(HttpServletRequest request,
                                                  @PathVariable("id") String id) {
        aiService.deleteConversation(current(request), id);
        return ok();
    }

    /**
     * GET /api/ai/history：读取当前用户的对话历史。
     *
     * @param request 当前请求
     * @return 对话历史
     */
    @GetMapping("/api/ai/history")
    public Map<String, Object> history(HttpServletRequest request) {
        return aiService.history(current(request));
    }

    /**
     * POST /api/ai/reset：清空当前用户的对话上下文。
     *
     * @param request 当前请求
     * @return 重置结果
     */
    @PostMapping("/api/ai/reset")
    public Map<String, Object> reset(HttpServletRequest request) {
        aiService.reset(current(request));
        return ok();
    }

    /**
     * POST /api/ai/reload：重新加载智能助手配置与知识上下文。
     *
     * @param request 当前请求
     * @return 重载结果
     */
    @PostMapping("/api/ai/reload")
    public Map<String, Object> reload(HttpServletRequest request) {
        aiService.reload(current(request));
        return ok();
    }

    // ---- 配置与模型 ----

    /**
     * GET /api/ai/config：读取智能助手配置。
     *
     * @param request 当前请求
     * @return 可见配置
     */
    @GetMapping("/api/ai/config")
    public Map<String, Object> config(HttpServletRequest request) {
        return aiService.config(current(request));
    }

    /**
     * GET /api/ai/config/access-options：读取可配置的访问范围选项。
     *
     * @param request 当前请求
     * @return 枚举选项
     */
    @GetMapping("/api/ai/config/access-options")
    public Map<String, Object> accessOptions(HttpServletRequest request) {
        return aiService.accessOptions(current(request));
    }

    /**
     * PUT /api/ai/config/module：开启或关闭智能助手模块。
     *
     * @param request 当前请求
     * @param body 含显式 enabled 布尔值的请求体
     * @return 开关状态
     */
    @PutMapping("/api/ai/config/module")
    public Map<String, Object> setModule(HttpServletRequest request,
                                         @RequestBody(required = false) Map<String, Object> body) {
        Object enabled = body == null ? null : body.get("enabled");
        if (!(enabled instanceof Boolean flag)) {
            throw ApiError.badRequest("请选择模块开关状态");
        }
        return aiService.setModule(current(request), flag);
    }

    /**
     * POST /api/ai/config/models：新增模型配置。
     *
     * @param request 当前请求
     * @param body 模型配置
     * @return 新增结果
     */
    @PostMapping("/api/ai/config/models")
    public Map<String, Object> createModel(HttpServletRequest request,
                                           @RequestBody(required = false) Map<String, Object> body) {
        return aiService.createModel(current(request), body == null ? Map.of() : body);
    }

    /**
     * PUT /api/ai/config/models/{id}：修改模型配置。
     *
     * @param request 当前请求
     * @param id 模型编号
     * @param body 待更新字段
     * @return 修改结果
     */
    @PutMapping("/api/ai/config/models/{id}")
    public Map<String, Object> updateModel(HttpServletRequest request,
                                           @PathVariable("id") String id,
                                           @RequestBody(required = false) Map<String, Object> body) {
        return aiService.updateModel(current(request), id, body == null ? Map.of() : body);
    }

    /**
     * DELETE /api/ai/config/models/{id}：删除模型配置。
     *
     * @param request 当前请求
     * @param id 模型编号
     * @return 删除结果
     */
    @DeleteMapping("/api/ai/config/models/{id}")
    public Map<String, Object> deleteModel(HttpServletRequest request, @PathVariable("id") String id) {
        aiService.deleteModel(current(request), id);
        return ok();
    }

    // ---- 辅助方法 ----

    /** 读取当前管理端登录用户快照。 */
    private static PermissionSnapshot current(HttpServletRequest request) {
        return AuthInterceptor.current(request);
    }

    /** 组装对话请求，保持与页面前端字段一致。 */
    private static AiService.ChatRequest chatRequest(Map<String, Object> body) {
        Map<String, Object> safe = body == null ? Map.of() : body;
        return new AiService.ChatRequest(
                str(safe, "message"),
                str(safe, "model"),
                str(safe, "runId"),
                attachmentsOf(safe),
                boolOf(safe, "allowTools", true),
                str(safe, "toolAccess"),
                boolOf(safe, "allowFileWrites", false),
                boolOf(safe, "deepThinking", false),
                str(safe, "conversationId")
        );
    }

    /** 读取附件标识列表，兼容字符串与对象。 */
    private static List<String> attachmentsOf(Map<String, Object> body) {
        Object items = body.get("attachments");
        if (!(items instanceof List<?> list)) {
            return List.of();
        }
        List<String> out = new java.util.ArrayList<>();
        for (Object item : list) {
            if (item instanceof String string && !string.isBlank()) {
                out.add(string.trim());
            } else if (item instanceof Map<?, ?> map) {
                Object id = map.get("id");
                if (id == null) {
                    id = map.get("fileId");
                }
                if (id != null && !String.valueOf(id).isBlank()) {
                    out.add(String.valueOf(id).trim());
                }
            }
        }
        return out;
    }

    /** 读取可选布尔值。 */
    private static boolean boolOf(Map<String, Object> body, String key, boolean fallback) {
        Object value = body.get(key);
        return value instanceof Boolean flag ? flag : fallback;
    }

    /** 安全读取文本字段。 */
    private static String str(Map<String, Object> body, String key) {
        Object value = body == null ? null : body.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }

    /** 读取来源地址，仅用于审计。 */
    private static String clientIp(HttpServletRequest request) {
        return PaymentService.clientIp(request.getHeader("X-Forwarded-For"), request.getRemoteAddr());
    }

    /** 统一成功响应。 */
    private static Map<String, Object> ok() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        return out;
    }
}
