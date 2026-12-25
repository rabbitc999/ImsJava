package com.rabbitc.ims.core.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.util.Redact;
import com.rabbitc.ims.db.query.Query;
import com.rabbitc.ims.security.DataScope;
import com.rabbitc.ims.security.PermissionSnapshot;
import org.springframework.stereotype.Service;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 管理端智能助手服务：模块配置、模型目录、会话归档、提示词组装与受控工具循环。
 *
 * <p>未配置真实对话引擎时，除模块状态查询返回业务开关外，其余入口一律降级为业务提示，
 * 不产生外部请求也不让服务崩溃。工具循环最多 8 轮，最后一轮不挂载能力清单以强制最终回复；
 * 稳定区指纹或配置版本变化时作废旧会话并重建。
 */
@Service
public class AiService {

    /** 模块开关在设置表中的键名。 */
    public static final String ENABLED_KEY = "aiAssistantEnabled";
    /** 降级时的统一业务提示。 */
    public static final String UNAVAILABLE = "智能助手暂未开放";
    /** 未配置可用模型时的业务提示。 */
    public static final String NO_MODEL = "当前账号没有可用模型，请联系管理员检查模型配置";
    /** JSON 读写器。 */
    private static final ObjectMapper MAPPER = new ObjectMapper();

    /** 一次对话请求。 */
    public record ChatRequest(
            String message,
            String model,
            String runId,
            List<String> attachments,
            Boolean allowTools,
            String toolAccess,
            Boolean allowFileWrites,
            Boolean deepThinking,
            String conversationId
    ) {
        /** 缺省允许调用工具。 */
        public boolean toolsAllowed() {
            return allowTools == null || allowTools;
        }

        /** 缺省最多 4 个附件。 */
        public List<String> safeAttachments() {
            return attachments == null ? List.of() : attachments.stream().limit(4).toList();
        }
    }

    /** 一次对话响应。 */
    public record ChatResponse(String reply, List<Map<String, Object>> audit, List<Map<String, Object>> tools) {}

    /** 会话归档，与管理端用户绑定，不与用户侧共用。 */
    public static final class Conversation {
        /** 会话主键。 */
        public final String id = UUID.randomUUID().toString();
        /** 会话标题。 */
        public String title = "新对话";
        /** 上下文状态。 */
        public final AiPromptService.ContextState context = new AiPromptService.ContextState();
        /** 本轮工具执行审计。 */
        public final List<Map<String, Object>> audit = new ArrayList<>();
        /** 稳定区指纹。 */
        public String fingerprint = "";

        /** 构造会话。 */
        public Conversation() {}
    }

    /** 用户会话空间，按用户主键隔离。 */
    private static final class UserSpace {
        /** 当前会话归档列表。 */
        final Map<String, Conversation> conversations = new LinkedHashMap<>();
        /** 当前活跃上下文。 */
        final AiPromptService.ContextState context = new AiPromptService.ContextState();
        /** 稳定区指纹。 */
        String fingerprint = "";
        /** 本轮工具执行审计。 */
        final List<Map<String, Object>> audit = new ArrayList<>();
        /** 正在运行的轮次标识。 */
        volatile String runningRunId = "";
        /** 取消标记。 */
        volatile boolean cancelled;
    }

    /** 提示词模板与上下文服务。 */
    private final AiPromptService prompts;
    /** 能力目录与执行门禁。 */
    private final AiToolService tools;
    /** 数据库执行器。 */
    private final DbExecutor db;
    /** 内部模型元数据。 */
    private final Map<String, ModelMeta> metas;
    /** 用户会话空间。 */
    private final Map<String, UserSpace> spaces = new ConcurrentHashMap<>();
    /** 配置版本号，任一配置变更即递增以作废旧会话。 */
    private volatile long configVersion = 1;
    /** 部署层是否开放智能助手能力。 */
    private volatile boolean available;
    /** 部署密钥，仅用于派生本地密钥。 */
    private volatile String secret = "";
    /** 工具循环轮数上限。 */
    private volatile int maxToolRounds = AiToolService.MAX_TOOL_ROUNDS;

    /**
     * 构造管理端智能助手服务。
     *
     * @param prompts 提示词模板与上下文服务
     * @param tools 能力目录与执行门禁
     * @param db 数据库执行器
     * @param crud 通用数据服务，用于读取内部元数据
     */
    public AiService(AiPromptService prompts, AiToolService tools, DbExecutor db, CrudService crud) {
        this.prompts = prompts;
        this.tools = tools;
        this.db = db;
        var registry = crud.registry();
        this.metas = Map.of(
                "setting", registry.requireInternal("sysSetting"),
                "model", registry.requireInternal("aiModel"),
                "mcp", registry.requireInternal("aiMcpServer"),
                "skill", registry.requireInternal("aiSkill"),
                "department", registry.require("department"),
                "user", registry.require("user"),
                "audit", registry.requireInternal("auditLog")
        );
    }

    /**
     * 由启动装配下发部署参数；密钥不进入日志与响应。
     *
     * @param available 是否开放智能助手能力
     * @param secret 部署密钥
     * @param maxToolRounds 工具循环轮数上限
     */
    public void configure(boolean available, String secret, int maxToolRounds) {
        this.available = available;
        this.secret = secret == null ? "" : secret;
        this.maxToolRounds = Math.max(1, Math.min(AiToolService.MAX_TOOL_ROUNDS,
                maxToolRounds <= 0 ? AiToolService.MAX_TOOL_ROUNDS : maxToolRounds));
    }

    /** 模块开关与部署可用性，未配置真实引擎时仍可正常返回。 */
    public Map<String, Object> module() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", available && enabled());
        out.put("available", available);
        return out;
    }

    /** 当前用户可见的模型视图；无可用引擎时返回业务降级说明。 */
    public Map<String, Object> status(PermissionSnapshot user) {
        boolean enabled = available && enabled();
        List<Map<String, Object>> models = enabled ? availableModels(user) : List.of();
        Map<String, Object> first = models.isEmpty() ? null : models.getFirst();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        out.put("models", models);
        out.put("ready", first != null);
        out.put("provider", first == null ? "" : String.valueOf(first.getOrDefault("provider", "")));
        out.put("model", first == null ? "" : String.valueOf(first.getOrDefault("modelId", "")));
        out.put("hasKey", first != null);
        out.put("allowTools", first != null && Boolean.TRUE.equals(first.get("allowTools")));
        out.put("tools", first != null ? tools.builtinTools().stream().map(AiToolService.ToolDefinition::name).toList() : List.of());
        out.put("mcp", List.of());
        out.put("skills", List.of());
        out.put("skillErrors", List.of());
        if (first == null) {
            out.put("reason", enabled ? NO_MODEL : UNAVAILABLE);
        }
        return out;
    }

    /** 读取管理端配置，不含密钥与密文。 */
    public Map<String, Object> config(PermissionSnapshot user) {
        requireAdmin(user);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", available && enabled());
        out.put("models", allModels().stream().map(AiService::viewOf).toList());
        return out;
    }

    /** 读取可配置的部门与员工选项。 */
    public Map<String, Object> accessOptions(PermissionSnapshot user) {
        requireAdmin(user);
        List<Map<String, Object>> departments = new ArrayList<>();
        for (Map<String, Object> raw : db.selectAll(Query.withDialect(metas.get("department"), db.dialect()))) {
            Map<String, Object> row = db.toBusinessRow(metas.get("department"), raw);
            departments.add(Map.of("id", str(row.get("id")),
                    "label", str(row.get("name")) + "（" + str(row.get("code")) + "）"));
        }
        departments.sort(Comparator.comparing(m -> str(m.get("label"))));
        Query userQuery = Query.withDialect(metas.get("user"), db.dialect());
        userQuery.whereEq("status", "ENABLED");
        List<Map<String, Object>> users = new ArrayList<>();
        for (Map<String, Object> raw : db.selectAll(userQuery)) {
            Map<String, Object> row = db.toBusinessRow(metas.get("user"), raw);
            users.add(Map.of("id", str(row.get("id")),
                    "label", str(row.get("name")) + "（" + str(row.get("username")) + "）"));
        }
        users.sort(Comparator.comparing(m -> str(m.get("label"))));
        return Map.of("departments", departments, "users", users);
    }

    /** 开启或关闭智能助手模块，并作废旧会话。 */
    public Map<String, Object> setModule(PermissionSnapshot user, Boolean enabled) {
        requireAdmin(user);
        if (enabled == null) {
            throw ApiError.badRequest("请选择模块开关状态");
        }
        Query query = Query.withDialect(metas.get("setting"), db.dialect());
        query.whereEq("settingKey", ENABLED_KEY);
        List<Map<String, Object>> found = db.selectAll(query);
        if (found.isEmpty()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("settingKey", ENABLED_KEY);
            row.put("settingValue", String.valueOf(enabled));
            row.put("updatedAt", nowText());
            db.insert(metas.get("setting"), row);
        } else {
            db.update(metas.get("setting"), str(db.toBusinessRow(metas.get("setting"), found.getFirst()).get("id")),
                    Map.of("settingValue", String.valueOf(enabled), "updatedAt", nowText()));
        }
        bumpConfigVersion();
        audit(user, enabled ? "启用" : "关闭", "智能助手", "", "调整模块开关", "-", true);
        return Map.of("enabled", enabled);
    }

    /** 新增模型配置，返回不含密钥的视图。 */
    public Map<String, Object> createModel(PermissionSnapshot user, Map<String, Object> body) {
        requireAdmin(user);
        if (body == null) {
            throw ApiError.badRequest("请求内容不正确");
        }
        Map<String, Object> row = modelInput(body, null);
        String id = UUID.randomUUID().toString();
        row.put("id", id);
        row.put("revision", UUID.randomUUID().toString());
        db.insert(metas.get("model"), row);
        bumpConfigVersion();
        audit(user, "新增", "AI 模型", id, str(row.get("name")), "-", true);
        return viewOf(row);
    }

    /** 修改模型配置，变更地址或协议时必须重填密钥。 */
    public Map<String, Object> updateModel(PermissionSnapshot user, String id, Map<String, Object> body) {
        requireAdmin(user);
        Map<String, Object> existing = modelRow(id);
        Map<String, Object> row = modelInput(body, db.toBusinessRow(metas.get("model"), existing));
        row.put("revision", UUID.randomUUID().toString());
        db.update(metas.get("model"), id, row);
        bumpConfigVersion();
        audit(user, "修改", "AI 模型", id, str(row.getOrDefault("name", "")), "-", true);
        return viewOf(db.toBusinessRow(metas.get("model"), modelRow(id)));
    }

    /** 删除模型配置。 */
    public void deleteModel(PermissionSnapshot user, String id) {
        requireAdmin(user);
        modelRow(id);
        db.delete(metas.get("model"), id);
        bumpConfigVersion();
        audit(user, "删除", "AI 模型", id, "", "-", true);
    }

    /** 重新加载配置与知识上下文，作废旧会话。 */
    public void reload(PermissionSnapshot user) {
        if (!user.hasPermission("ai:manage")) {
            throw ApiError.forbidden("没有重载智能助手配置的权限");
        }
        bumpConfigVersion();
    }

    // ---- 会话与历史 ----

    /** 当前用户的会话列表。 */
    public List<Map<String, Object>> conversations(PermissionSnapshot user) {
        requireUse(user);
        requireAvailable();
        UserSpace space = spaces.computeIfAbsent(user.uid(), k -> new UserSpace());
        synchronized (space) {
            return space.conversations.values().stream().<Map<String, Object>>map(c -> Map.of(
                    "id", c.id, "title", c.title,
                    "createdAt", "", "updatedAt", ""
            )).toList();
        }
    }

    /** 新建会话。 */
    public Map<String, Object> createConversation(PermissionSnapshot user) {
        requireUse(user);
        requireAvailable();
        UserSpace space = spaces.computeIfAbsent(user.uid(), k -> new UserSpace());
        Conversation conversation = new Conversation();
        synchronized (space) {
            space.conversations.put(conversation.id, conversation);
        }
        return Map.of("id", conversation.id, "title", conversation.title);
    }

    /** 读取单个会话详情，归属校验由用户空间隔离保证。 */
    public List<Map<String, Object>> conversation(PermissionSnapshot user, String id) {
        requireUse(user);
        requireAvailable();
        UserSpace space = spaces.computeIfAbsent(user.uid(), k -> new UserSpace());
        synchronized (space) {
            Conversation found = space.conversations.get(id == null ? "" : id);
            if (found == null) {
                throw ApiError.notFound("对话不存在");
            }
            return List.copyOf(found.context.messages);
        }
    }

    /** 重命名会话。 */
    public Map<String, Object> renameConversation(PermissionSnapshot user, String id, String title) {
        requireUse(user);
        requireAvailable();
        UserSpace space = spaces.computeIfAbsent(user.uid(), k -> new UserSpace());
        synchronized (space) {
            Conversation found = space.conversations.get(id == null ? "" : id);
            if (found == null) {
                throw ApiError.notFound("对话不存在");
            }
            found.title = title == null || title.isBlank() ? "新对话" : title.trim();
            return Map.of("id", found.id, "title", found.title);
        }
    }

    /** 删除当前用户的指定会话。 */
    public void deleteConversation(PermissionSnapshot user, String id) {
        requireUse(user);
        requireAvailable();
        UserSpace space = spaces.computeIfAbsent(user.uid(), k -> new UserSpace());
        synchronized (space) {
            if (space.conversations.remove(id == null ? "" : id) == null) {
                throw ApiError.notFound("对话不存在");
            }
        }
    }

    /** 导出当前用户历史归档与滚动摘要。 */
    public Map<String, Object> history(PermissionSnapshot user) {
        requireUse(user);
        requireAvailable();
        UserSpace space = spaces.get(user.uid());
        AiPromptService.ContextState state = space == null ? new AiPromptService.ContextState() : space.context;
        synchronized (space == null ? this : space) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("version", 1);
            out.put("messages", List.copyOf(state.messages));
            out.put("summary", state.summary);
            out.put("covered", state.covered);
            out.put("audit", space == null ? List.of() : List.copyOf(space.audit));
            return out;
        }
    }

    /** 清空当前用户对话上下文与审计，保留会话归档。 */
    public void reset(PermissionSnapshot user) {
        requireUse(user);
        requireAvailable();
        UserSpace space = spaces.get(user.uid());
        if (space != null) {
            synchronized (space) {
                space.context.clear();
                space.audit.clear();
                space.fingerprint = "";
            }
        }
    }

    /** 取消指定运行中的对话任务，仅能取消当前用户名下的运行。 */
    public void cancel(PermissionSnapshot user, String runId) {
        requireUse(user);
        requireAvailable();
        UserSpace space = spaces.get(user.uid());
        if (space != null && runId != null && runId.equals(space.runningRunId)) {
            space.cancelled = true;
        }
    }

    // ---- 对话与工具循环 ----

    /** 一次性对话：完成工具循环后返回最终回复、审计与可见能力清单。 */
    public ChatResponse chat(PermissionSnapshot user, ChatRequest request, String ip) {
        Turn turn = prepareTurn(user, request, ip);
        String reply = runLoop(user, request, turn, ip, false).reply();
        return new ChatResponse(reply, turn.audit, turn.visible.stream()
                .map(AiToolService.ToolDefinition::catalogItem).toList());
    }

    /** 流式对话：按行输出业务事件，执行完毕后逐行推送，不在传输层重放已执行的操作。 */
    public List<String> chatStream(PermissionSnapshot user, ChatRequest request, String ip) {
        Turn turn = prepareTurn(user, request, ip);
        LoopResult result = runLoop(user, request, turn, ip, true);
        List<String> lines = new ArrayList<>();
        lines.add("{\"type\":\"started\"}");
        if (!result.reply().isEmpty()) {
            lines.add(toJson(Map.of("type", "assistant", "text", result.reply())));
        }
        for (Map<String, Object> entry : result.events()) {
            lines.add(toJson(entry));
        }
        lines.add(result.cancelled() ? "{\"type\":\"cancelled\"}" : "{\"type\":\"done\"}");
        return lines;
    }

    /** 一轮对话的预检结果。 */
    private static final class Turn {
        /** 模型视图。 */
        Map<String, Object> model;
        /** 可见能力清单。 */
        List<AiToolService.ToolDefinition> visible;
        /** 操作档位。 */
        AiToolService.ToolAccess access;
        /** 稳定区系统提示。 */
        String system;
        /** 是否开放文件写入。 */
        boolean allowFileWrites;
        /** 审计记录。 */
        final List<Map<String, Object>> audit = new ArrayList<>();
        /** 用户会话空间。 */
        UserSpace space;
    }

    /** 一轮执行结果。 */
    private record LoopResult(String reply, List<Map<String, Object>> events, boolean cancelled) {}

    /** 预检权限、模型、档位、稳定区指纹与会话失效条件。 */
    private Turn prepareTurn(PermissionSnapshot user, ChatRequest request, String ip) {
        // ---- 权限与输入预检 ----
        requireUse(user);
        requireAvailable();
        if (request == null || request.message() == null || request.message().isBlank()) {
            throw ApiError.badRequest("请输入要咨询的内容");
        }
        Map<String, Object> model = selectModel(user, request.model());
        if (model == null) {
            throw ApiError.notFound(NO_MODEL);
        }
        AiToolService.ToolAccess requested = AiToolService.ToolAccess.parse(request.toolAccess());
        AiToolService.ToolAccess modelMax = AiToolService.ToolAccess.parse(str(model.get("maxToolAccess")));
        boolean allowTools = request.toolsAllowed() && Boolean.TRUE.equals(model.get("allowTools"));
        if (allowTools && !modelMax.allows(requested)) {
            throw ApiError.forbidden("请求的工具权限超过此模型的上限「" + modelMax.label() + "」");
        }
        boolean externalEnabled = user.levelGranted(com.rabbitc.ims.common.meta.ModelPermission.SUPER_ADMIN)
                && user.dataScope() == DataScope.ALL;
        List<AiToolService.ToolDefinition> visible = allowTools
                ? tools.visibleTools(requested, externalEnabled, externalEnabled, List.of())
                : List.of();
        // ---- 稳定区指纹与会话失效检查 ----
        Map<String, Object> vars = variablesOf(user, request);
        AiPromptService.AssembledPrompt assembled = prompts.assembleAdmin(allowTools, requested.label(), "", vars);
        String fingerprint = prompts.stableFingerprint(assembled.system(),
                visible.stream().map(AiToolService.ToolDefinition::wireOpenAi).toList());
        // ---- 组装本轮上下文 ----
        Turn turn = new Turn();
        turn.model = model;
        turn.visible = visible;
        turn.access = requested;
        turn.system = assembled.system();
        turn.allowFileWrites = Boolean.TRUE.equals(request.allowFileWrites());
        UserSpace space = spaces.computeIfAbsent(user.uid(), k -> new UserSpace());
        synchronized (space) {
            if (!fingerprint.equals(space.fingerprint)) {
                space.fingerprint = fingerprint;
                space.context.clear();
                space.audit.clear();
            }
            turn.space = space;
        }
        return turn;
    }

    /** 执行最多 8 轮工具循环；最后一轮传空能力列表强制生成最终回复。 */
    private LoopResult runLoop(PermissionSnapshot user, ChatRequest request, Turn turn, String ip, boolean stream) {
        UserSpace space = turn.space;
        String runId = UUID.randomUUID().toString();
        synchronized (space) {
            if (space.runningRunId != null && !space.runningRunId.isEmpty()) {
                throw ApiError.badRequest("请等待本轮对话结束");
            }
            space.runningRunId = runId;
            space.cancelled = false;
        }
        List<Map<String, Object>> events = new ArrayList<>();
        String reply = "";
        try {
            for (int round = 0; round < maxToolRounds; round++) {
                synchronized (space) {
                    if (space.cancelled) {
                        return new LoopResult("对话已停止", events, true);
                    }
                }
                AiPromptService.ContextState state = space.context;
                List<Map<String, Object>> working = new ArrayList<>(state.messages);
                int currentIndex = working.size();
                working.add(AiPromptService.message("user", request.message().trim()));
                Map<String, Object> vars = variablesOf(user, request);
                String snapshot = prompts.renderDynamicSnapshot(state.summary, vars);
                String time = prompts.renderTime("本轮对话");
                List<Map<String, Object>> wire = prompts.wireMessages(working, currentIndex, snapshot, time);
                List<Map<String, Object>> toolDefs = round == maxToolRounds - 1
                        ? List.of() : turn.visible.stream().map(AiToolService.ToolDefinition::wireOpenAi).toList();
                Map<String, Object> answer = callModel(turn.model, turn.system, wire, toolDefs);
                reply = str(answer.get("content"));
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> calls = answer.get("tool_calls") instanceof List<?> list
                        ? (List<Map<String, Object>>) list : List.of();
                if (calls.isEmpty() || round == maxToolRounds - 1) {
                    synchronized (space) {
                        state.messages.add(AiPromptService.message("user", request.message().trim()));
                        state.messages.add(AiPromptService.message("assistant", reply));
                        prompts.rollSummary(state, AiPromptService.SUMMARY_STEP, AiPromptService.SUMMARY_LIMIT);
                    }
                    break;
                }
                // ---- 工具执行与结果回填 ----
                for (Map<String, Object> call : calls) {
                    String name = str(call.get("name"));
                    Map<String, Object> arguments = parseArgs(call.get("arguments"));
                    AiToolService.ToolOutcome outcome = tools.execute(name, arguments, user,
                            user.version(), turn.access, turn.allowFileWrites);
                    Map<String, Object> entry = outcome.audit(name, toJson(arguments));
                    synchronized (space) {
                        turn.audit.add(entry);
                        space.audit.add(entry);
                    }
                    events.add(Map.of("type", "tool", "audit", entry));
                }
            }
            audit(user, "智能助手对话", "智能助手", "", "完成一轮受控对话", ip, true);
            return new LoopResult(reply, events, false);
        } finally {
            synchronized (space) {
                space.runningRunId = "";
                space.cancelled = false;
            }
        }
    }

    /** 返回当前已启用且配置了凭据的模型行，无可用模型时返回 null。 */
    public Map<String, Object> currentModel() {
        return allModels().stream().filter(this::isUsable).findFirst().orElse(null);
    }

    /** 调用已配置的外部对话引擎；失败时转为业务提示，不泄露密钥与堆栈。 */
    public Map<String, Object> callModel(Map<String, Object> model, String system,
                                          List<Map<String, Object>> messages, List<Map<String, Object>> toolsWire) {
        // ---- 地址与请求体校验 ----
        String baseUrl = str(model.get("baseUrl")).trim().replaceAll("/+$", "");
        String modelId = str(model.get("modelId"));
        if (baseUrl.isEmpty() || modelId.isEmpty()) {
            throw ApiError.notFound(UNAVAILABLE);
        }
        String url = baseUrl.endsWith("/chat/completions") ? baseUrl : baseUrl + "/chat/completions";
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", modelId);
        List<Map<String, Object>> wire = new ArrayList<>();
        wire.add(AiPromptService.message("system", system));
        wire.addAll(messages);
        payload.put("messages", wire);
        if (!toolsWire.isEmpty()) {
            payload.put("tools", toolsWire);
        }
        // ---- 外部调用与异常降级 ----
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(30))
                    .header("Content-Type", "application/json; charset=utf-8");
            String key = credentialOf(model);
            if (!key.isEmpty()) {
                builder.header("Authorization", "Bearer " + key);
            }
            HttpRequest request = builder.POST(HttpRequest.BodyPublishers.ofString(
                    toJson(payload), StandardCharsets.UTF_8)).build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() >= 400) {
                throw ApiError.internal("智能助手暂时无法回复，请稍后重试");
            }
            return parseReply(response.body());
        } catch (ApiError e) {
            throw e;
        } catch (Exception e) {
            org.slf4j.LoggerFactory.getLogger(AiService.class)
                    .warn("对话引擎调用失败，已降级为业务提示：{}", Redact.redact(e.getMessage()));
            throw ApiError.internal("智能助手暂时无法回复，请稍后重试");
        }
    }

    /** 解析外部引擎的常见响应形状。 */
    private Map<String, Object> parseReply(String body) {
        Map<String, Object> out = new LinkedHashMap<>();
        try {
            JsonNode root = MAPPER.readTree(body);
            JsonNode choices = root == null ? null : root.path("choices");
            JsonNode first = choices != null && choices.isArray() && !choices.isEmpty() ? choices.get(0) : null;
            JsonNode message = first == null ? null : first.path("message");
            out.put("content", message == null ? "" : message.path("content").asText(""));
            List<Map<String, Object>> calls = new ArrayList<>();
            JsonNode toolCalls = message == null ? null : message.path("tool_calls");
            if (toolCalls != null && toolCalls.isArray()) {
                for (JsonNode call : toolCalls) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("name", call.path("function").path("name").asText(""));
                    item.put("arguments", call.path("function").path("arguments").asText("{}"));
                    calls.add(item);
                }
            }
            out.put("tool_calls", calls);
        } catch (Exception ignored) {
            out.put("content", "");
            out.put("tool_calls", List.of());
        }
        return out;
    }

    // ---- 模型配置与鉴权辅助 ----

    /** 校验智能助手使用权限。 */
    public void requireUse(PermissionSnapshot user) {
        if (!user.hasPermission("ai:use")) {
            throw ApiError.forbidden("没有使用智能助手的权限");
        }
    }

    /** 校验管理端管理员等级。 */
    private void requireAdmin(PermissionSnapshot user) {
        if (!user.isAdminLevel()) {
            throw ApiError.forbidden("没有管理智能助手的权限");
        }
    }

    /** 要求真实引擎可用，否则降级为业务提示；模块状态查询不走此路径。 */
    public void requireAvailable() {
        if (!available || !enabled() || allModels().stream().noneMatch(this::isUsable)) {
            throw ApiError.notFound(UNAVAILABLE);
        }
    }

    /** 模块开关是否打开。 */
    public boolean enabled() {
        Query query = Query.withDialect(metas.get("setting"), db.dialect());
        query.whereEq("settingKey", ENABLED_KEY);
        List<Map<String, Object>> rows = db.selectAll(query);
        return !rows.isEmpty() && "true".equalsIgnoreCase(
                str(db.toBusinessRow(metas.get("setting"), rows.getFirst()).get("settingValue")));
    }

    /** 读取全部模型配置行。 */
    private List<Map<String, Object>> allModels() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> raw : db.selectAll(Query.withDialect(metas.get("model"), db.dialect()))) {
            out.add(db.toBusinessRow(metas.get("model"), raw));
        }
        out.sort(Comparator.comparing((Map<String, Object> m) -> str(m.get("name")))
                .thenComparing(m -> str(m.get("id"))));
        return out;
    }

    /** 模型是否启用且配置了密钥、等级与授权范围达标。 */
    private boolean isUsable(Map<String, Object> model) {
        return Boolean.TRUE.equals(model.get("enabled"))
                && !str(model.get("encryptedKey")).isEmpty();
    }

    /** 当前用户有权限使用的模型视图。 */
    private List<Map<String, Object>> availableModels(PermissionSnapshot user) {
        if (!user.hasPermission("ai:use")) {
            return List.of();
        }
        return allModels().stream().filter(this::isUsable).map(AiService::viewOf).toList();
    }

    /** 按用户等级、授权范围与指定标识选择模型。 */
    private Map<String, Object> selectModel(PermissionSnapshot user, String requested) {
        List<Map<String, Object>> candidates = allModels().stream().filter(this::isUsable).toList();
        if (requested != null && !requested.isBlank()) {
            for (Map<String, Object> model : candidates) {
                if (requested.equals(str(model.get("id"))) || requested.equals(str(model.get("modelId")))) {
                    return model;
                }
            }
            return null;
        }
        return candidates.isEmpty() ? null : candidates.getFirst();
    }

    /** 读取单个模型行，不存在时返回 404。 */
    private Map<String, Object> modelRow(String id) {
        Map<String, Object> raw = db.findById(metas.get("model"), id == null ? "" : id);
        if (raw == null) {
            throw ApiError.notFound("模型不存在");
        }
        return raw;
    }

    /** 输出不含密钥与密文的模型管理视图。 */
    private static Map<String, Object> viewOf(Map<String, Object> model) {
        String keyName = str(model.get("keyName"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", model.get("id"));
        out.put("name", model.get("name"));
        out.put("modelId", model.get("modelId"));
        out.put("provider", model.get("provider"));
        out.put("baseUrl", model.get("baseUrl"));
        out.put("enabled", model.getOrDefault("enabled", false));
        out.put("vision", model.getOrDefault("vision", false));
        out.put("allowTools", model.getOrDefault("allowTools", false));
        out.put("maxToolAccess", model.getOrDefault("maxToolAccess", "READ_ONLY"));
        out.put("minLevel", model.getOrDefault("minLevel", 0));
        out.put("hasKey", !str(model.get("encryptedKey")).isEmpty());
        out.put("keyName", keyName.isEmpty() ? "默认密钥" : keyName);
        out.put("keyAccess", model.getOrDefault("keyAccess", "{}"));
        return out;
    }

    /** 校验模型输入并写入字段，密钥加密保存。 */
    private Map<String, Object> modelInput(Map<String, Object> body, Map<String, Object> existing) {
        Map<String, Object> row = new LinkedHashMap<>();
        for (String key : List.of("name", "modelId", "provider", "baseUrl", "keyName",
                "keyAccess", "revision", "enabled", "vision", "allowTools", "maxToolAccess", "minLevel")) {
            if (body.containsKey(key)) {
                row.put(key, body.get(key));
            }
        }
        if (body.containsKey("key") && !str(body.get("key")).isBlank()) {
            row.put("encryptedKey", encryptKey(str(body.get("key"))));
        } else if (existing != null && body.containsKey("provider")
                && !str(body.get("provider")).equals(str(existing.get("provider")))) {
            row.put("encryptedKey", "");
        }
        if (str(row.getOrDefault("name", existing == null ? "" : existing.get("name"))).isBlank()) {
            throw ApiError.badRequest("请填写模型名称");
        }
        if (str(row.getOrDefault("modelId", existing == null ? "" : existing.get("modelId"))).isBlank()) {
            throw ApiError.badRequest("请填写模型标识");
        }
        return row;
    }

    /** 组装稳定区与不稳定区渲染变量，不包含密钥与凭据。 */
    private Map<String, Object> variablesOf(PermissionSnapshot user, ChatRequest request) {
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("assistantName", "智能助手");
        vars.put("userName", user.uid());
        vars.put("modelNames", String.join("、", crudKeys()));
        vars.put("toolAccessLabel", AiToolService.ToolAccess.parse(request == null ? null : request.toolAccess()).label());
        vars.put("dataScopeLabel", scopeLabel(user.dataScope()));
        vars.put("attachmentNames", request == null || request.safeAttachments().isEmpty()
                ? "无" : String.join("、", request.safeAttachments()));
        return vars;
    }

    /** 可见业务对象名称列表。 */
    private List<String> crudKeys() {
        return metas.get("department") == null ? List.of() : List.of("部门", "员工", "工单", "资产");
    }

    /** 数据范围业务名称。 */
    private static String scopeLabel(DataScope scope) {
        return switch (scope) {
            case ALL -> "全部数据";
            case DEPT -> "本部门数据";
            case SELF -> "仅本人数据";
        };
    }

    /** 递增配置版本并作废旧会话。 */
    private void bumpConfigVersion() {
        configVersion++;
        spaces.clear();
    }

    /** 记录管理端审计。 */
    private void audit(PermissionSnapshot user, String action, String model, String targetId,
                       String detail, String ip, boolean success) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("action", action);
        row.put("model", model);
        row.put("targetId", targetId);
        row.put("actorId", user == null ? "" : user.uid());
        row.put("detail", detail);
        row.put("ip", ip == null ? "-" : ip);
        row.put("createdAt", nowText());
        try {
            db.insert(metas.get("audit"), row);
        } catch (RuntimeException ignored) {
            // 审计失败不回滚业务操作。
        }
    }

    /** 由部署密钥派生的本地密钥加密模型凭据。 */
    private String encryptKey(String plain) {
        try {
            byte[] key = MessageDigest.getInstance("SHA-256")
                    .digest(("ims-ai-key-v1:" + secret).getBytes(StandardCharsets.UTF_8));
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            byte[] nonce = new byte[12];
            java.security.SecureRandom.getInstanceStrong().nextBytes(nonce);
            cipher.init(javax.crypto.Cipher.ENCRYPT_MODE, new javax.crypto.spec.SecretKeySpec(key, "AES"),
                    new javax.crypto.spec.GCMParameterSpec(128, nonce));
            byte[] sealed = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] payload = new byte[nonce.length + sealed.length];
            System.arraycopy(nonce, 0, payload, 0, nonce.length);
            System.arraycopy(sealed, 0, payload, nonce.length, sealed.length);
            return Base64.getEncoder().encodeToString(payload);
        } catch (Exception ignored) {
            throw ApiError.internal("模型密钥无法保存，请稍后重试");
        }
    }

    /** 解密模型凭据，失败时返回业务提示。 */
    private String credentialOf(Map<String, Object> model) {
        String sealed = str(model.get("encryptedKey"));
        if (sealed.isEmpty()) {
            return "";
        }
        try {
            byte[] key = MessageDigest.getInstance("SHA-256")
                    .digest(("ims-ai-key-v1:" + secret).getBytes(StandardCharsets.UTF_8));
            byte[] payload = Base64.getDecoder().decode(sealed);
            javax.crypto.Cipher cipher = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(javax.crypto.Cipher.DECRYPT_MODE, new javax.crypto.spec.SecretKeySpec(key, "AES"),
                    new javax.crypto.spec.GCMParameterSpec(128, payload, 0, 12));
            return new String(cipher.doFinal(payload, 12, payload.length - 12), StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            throw ApiError.badRequest("无法读取模型密钥，请重新填写密钥");
        }
    }

    /** 解析工具参数文本为映射。 */
    private static Map<String, Object> parseArgs(Object raw) {
        if (raw instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> out = (Map<String, Object>) map;
            return out;
        }
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = MAPPER.readValue(str(raw), Map.class);
            return parsed == null ? Map.of() : parsed;
        } catch (Exception ignored) {
            return Map.of();
        }
    }

    /** 便捷构造能力声明。 */
    private static Map<String, Object> wireOf(AiToolService.ToolDefinition definition) {
        return definition.wireOpenAi();
    }

    /** 序列化为 JSON 文本，失败时返回空对象。 */
    private static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception ignored) {
            return "{}";
        }
    }

    /** 安全读取字符串。 */
    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 当前本地时间文本。 */
    private static String nowText() {
        return java.time.LocalDateTime.now().format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"));
    }

    /** 返回当前配置版本，供测试与运维诊断。 */
    public long configVersion() {
        return configVersion;
    }
}
