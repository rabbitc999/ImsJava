package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.OperatorType;
import com.rabbitc.ims.db.query.Query;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 用户侧独立智能助手服务：教师端与学生端各自隔离的状态、对话、历史与只读能力。
 *
 * <p>会话与归档按「入口编号 + 账号」隔离，不与管理端智能助手共用提示词、会话、能力集或审计空间；
 * 能力名统一使用 {@code portal_} 前缀，只开放只读查询，不提供写入、账号身份、支付与退款操作。
 * 涉及密码、邮箱换绑、支付与退款时只引导用户走本人验证流程，助手不代为执行。
 */
@Service
public class PortalAiService {

    /** 通用用户侧只读能力名称。 */
    public static final List<String> COMMON_TOOLS = List.of(
            "portal_catalog", "portal_my_paper", "portal_my_progress", "portal_my_score", "portal_notice"
    );
    /** 教师端额外只读能力名称。 */
    public static final String TEACHER_EXTRA_TOOL = "portal_my_students";
    /** 用户侧审计动作前缀，与管理端审计空间隔离。 */
    private static final String AUDIT_ACTION = "用户侧智能助手";

    /** 用户侧对话请求，只接收文字、会话编号与能力开关，不接收归属字段。 */
    public record PortalChatRequest(String message, String conversationId, Boolean allowTools) {
        /** 缺省开放只读查询能力。 */
        public boolean toolsAllowed() {
            return allowTools == null || allowTools;
        }
    }

    /** 用户侧只读能力定义。 */
    public record PortalTool(String name, String guidance, String description, Map<String, Object> schema) {
        /** 生成通用对话协议下的能力声明。 */
        public Map<String, Object> wire() {
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", name);
            function.put("description", description);
            function.put("parameters", schema);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("type", "function");
            out.put("function", function);
            return out;
        }

        /** 提示词简表使用的摘要项。 */
        public Map<String, Object> catalogItem() {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", name);
            item.put("guidance", guidance);
            item.put("description", description);
            return item;
        }
    }

    /** 单个入口账号的独立会话与上下文。 */
    private static final class PortalSession {
        /** 上下文状态。 */
        final AiPromptService.ContextState context = new AiPromptService.ContextState();
        /** 本轮工具审计。 */
        final List<Map<String, Object>> audit = new ArrayList<>();
        /** 稳定区指纹。 */
        String fingerprint = "";
        /** 会话归档，按归档编号隔离。 */
        final Map<String, List<Map<String, Object>>> conversations = new LinkedHashMap<>();
        /** 运行中的轮次标识。 */
        volatile String runningRunId = "";
        /** 取消标记。 */
        volatile boolean cancelled;
    }

    /** 提示词模板与上下文服务。 */
    private final AiPromptService prompts;
    /** 用户侧身份核验服务。 */
    private final AiPortalAuthService portalAuth;
    /** 数据库执行器。 */
    private final DbExecutor db;
    /** 管理端模型配置与调用入口，仅复用模型连接，不复用会话与能力。 */
    private final AiService aiService;
    /** 内部模型元数据集合。 */
    private final Map<String, ModelMeta> metas;

    /** 公告模型为可选配置，未登记时相关能力返回空结果。 */
    private final ModelMeta noticeMeta;
    /** 独立会话空间，键为入口编号 + 账号主键。 */
    private final Map<String, PortalSession> sessions = new ConcurrentHashMap<>();
    /** 部署层是否开放用户侧智能助手。 */
    private volatile boolean available;

    /**
     * 构造用户侧智能助手服务。
     *
     * @param prompts 提示词模板与上下文服务
     * @param portalAuth 用户侧身份核验服务
     * @param db 数据库执行器
     * @param crud 通用数据服务，用于读取内部元数据
     * @param aiService 模型配置与调用入口
     */
    public PortalAiService(AiPromptService prompts, AiPortalAuthService portalAuth, DbExecutor db,
                           CrudService crud, AiService aiService) {
        this.prompts = prompts;
        this.portalAuth = portalAuth;
        this.db = db;
        this.aiService = aiService;
        var registry = crud.registry();
        this.metas = Map.of(
                "paper", registry.requireInternal("disPaper"),
                "progress", registry.requireInternal("disProgress"),
                "score", registry.requireInternal("disScore"),
                "department", registry.requireInternal("disDepartment"),
                "profession", registry.requireInternal("disProfession"),
                "class", registry.requireInternal("disClass"),
                "direction", registry.requireInternal("disDirection"),
                "student", registry.requireInternal("disStudent"),
                "audit", registry.requireInternal("auditLog")
        );
        this.noticeMeta = registry.get("disNotice");
    }

    /** 由启动装配下发部署开关。 */
    public void configure(boolean available) {
        this.available = available;
    }

    /** 生成当前入口可见的只读能力白名单；教师端额外包含所带学生概况查询。 */
    public static List<PortalTool> portalTools(String portal) {
        List<PortalTool> out = new ArrayList<>();
        out.add(tool("portal_catalog", "浏览本入口公开内容",
                "浏览本入口公开的院系、专业、班级与研究方向等基础信息。参数 keyword 可选，用于按名称筛选（最多 40 字，不含通配符）；limit 可选，范围 1–20，缺省 10。不返回其他入口或个人数据。",
                Map.of("type", "object", "properties", Map.of(
                        "keyword", Map.of("type", "string", "maxLength", 40),
                        "limit", Map.of("type", "integer", "minimum", 1, "maximum", 20)),
                        "additionalProperties", false)));
        out.add(tool("portal_my_paper", "查看本人论文与当前阶段",
                "查询当前账号本人名下的论文题目、当前阶段、届别与课题信息；不传参数。学生仅查本人论文，教师仅查本人指导的论文，归属由服务端按登录账号注入，不能指定其他人的编号。",
                Map.of("type", "object", "properties", Map.of(), "additionalProperties", false)));
        out.add(tool("portal_my_progress", "查看本人过程节点",
                "查询当前账号相关论文的过程节点与审核意见。参数 stageCode 可选，用于按阶段码筛选（最多 40 位大写字母或下划线）；limit 可选，范围 1–30，缺省 20。论文范围由服务端按登录账号注入，不能指定他人的论文编号。",
                Map.of("type", "object", "properties", Map.of(
                        "stageCode", Map.of("type", "string", "maxLength", 40),
                        "limit", Map.of("type", "integer", "minimum", 1, "maximum", 30)),
                        "additionalProperties", false)));
        out.add(tool("portal_my_score", "查看本人成绩",
                "查询当前账号相关论文的评分、等级与评定状态；不传参数。学生仅查本人成绩，教师仅查本人指导论文的成绩，归属由服务端按登录账号注入。",
                Map.of("type", "object", "properties", Map.of(), "additionalProperties", false)));
        out.add(tool("portal_notice", "查看本入口公告",
                "查看本入口的通知公告。参数 keyword 可选，用于按标题筛选（最多 40 字，不含通配符）；limit 可选，范围 1–20，缺省 10。只返回本入口公开公告。",
                Map.of("type", "object", "properties", Map.of(
                        "keyword", Map.of("type", "string", "maxLength", 40),
                        "limit", Map.of("type", "integer", "minimum", 1, "maximum", 20)),
                        "additionalProperties", false)));
        if (AiPortalAuthService.PORTAL_TEACHER.equals(portal)) {
            out.add(tool(TEACHER_EXTRA_TOOL, "查看本人所带学生概况",
                    "查询当前指导教师本人所带学生的姓名、学号、届别、状态与班级概况。参数 keyword 可选，用于按姓名筛选（最多 40 字，不含通配符）；limit 可选，范围 1–30，缺省 20。指导关系由服务端按登录账号注入，不返回其他教师所带学生。",
                    Map.of("type", "object", "properties", Map.of(
                            "keyword", Map.of("type", "string", "maxLength", 40),
                            "limit", Map.of("type", "integer", "minimum", 1, "maximum", 30)),
                            "additionalProperties", false)));
        }
        return out;
    }

    /** 当前入口的开放状态、可用模型与本入口可见能力清单。 */
    public Map<String, Object> status(AiPortalAuthService.PortalIdentity user) {
        boolean enabled = available && Boolean.TRUE.equals(aiService.module().get("enabled"))
                && aiService.currentModel() != null;
        Map<String, Object> model = enabled ? aiService.currentModel() : null;
        boolean allowTools = model != null && Boolean.TRUE.equals(model.get("allowTools"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        out.put("ready", model != null);
        out.put("model", model == null ? "" : String.valueOf(model.getOrDefault("modelId", "")));
        out.put("allowTools", allowTools);
        out.put("tools", allowTools
                ? portalTools(user.portal()).stream().map(PortalTool::name).toList() : List.of());
        if (model == null) {
            out.put("reason", AiService.UNAVAILABLE);
        }
        return out;
    }

    /** 执行一轮用户侧对话，返回最终回复、可见能力清单与本轮工具审计。 */
    public Map<String, Object> chat(AiPortalAuthService.PortalIdentity user, PortalChatRequest request, String ip) {
        // ---- 请求校验、引擎检查与可见能力确定 ----
        if (request == null || request.message() == null || request.message().isBlank()) {
            throw ApiError.badRequest("请输入要咨询的内容");
        }
        if (request.conversationId() != null && !isUuidText(request.conversationId())) {
            throw ApiError.notFound("对话不存在");
        }
        Map<String, Object> model = requireEngine();
        List<PortalTool> tools = Boolean.TRUE.equals(model.get("allowTools")) && request.toolsAllowed()
                ? portalTools(user.portal()) : List.of();
        // ---- 账号会话定位与运行轮次占位 ----
        String sessionKey = sessionKey(user);
        PortalSession session = sessions.computeIfAbsent(sessionKey, k -> new PortalSession());
        String runId = UUID.randomUUID().toString();
        synchronized (session) {
            if (!session.runningRunId.isEmpty()) {
                throw ApiError.badRequest("请等待本轮对话结束");
            }
            session.runningRunId = runId;
            session.cancelled = false;
        }
        try {
            // ---- 提示词组装与稳定区指纹失效重建 ----
            Map<String, Object> vars = variablesOf(user, tools);
            AiPromptService.AssembledPrompt assembled = prompts.assemblePortal(
                    !tools.isEmpty(), "仅查询公开与本人内容", portalName(user.portal()),
                    portalRoleLabel(user), "", vars);
            String fingerprint = prompts.stableFingerprint(assembled.system(),
                    tools.stream().map(PortalTool::wire).toList());
            synchronized (session) {
                if (!fingerprint.equals(session.fingerprint)) {
                    session.fingerprint = fingerprint;
                    session.context.clear();
                    session.audit.clear();
                    session.conversations.clear();
                }
            }
            // ---- 多轮模型调用、只读工具执行与上下文更新 ----
            String reply = "";
            int rounds = Math.min(AiToolService.MAX_TOOL_ROUNDS, Math.max(1, 8));
            for (int round = 0; round < rounds; round++) {
                synchronized (session) {
                    if (session.cancelled) {
                        reply = "对话已停止";
                        break;
                    }
                }
                List<Map<String, Object>> working;
                int currentIndex;
                String snapshot;
                synchronized (session) {
                    working = new ArrayList<>(session.context.messages);
                    currentIndex = working.size();
                    working.add(AiPromptService.message("user", request.message().trim()));
                    snapshot = prompts.renderPortalDynamicSnapshot(session.context.summary, vars);
                }
                String time = prompts.renderTime("本轮对话");
                List<Map<String, Object>> wire = prompts.wireMessages(working, currentIndex, snapshot, time);
                List<Map<String, Object>> wireTools = round == rounds - 1
                        ? List.of() : tools.stream().map(PortalTool::wire).toList();
                Map<String, Object> answer = aiService.callModel(model, assembled.system(), wire, wireTools);
                reply = String.valueOf(answer.getOrDefault("content", ""));
                @SuppressWarnings("unchecked")
                List<Map<String, Object>> calls = answer.get("tool_calls") instanceof List<?> list
                        ? (List<Map<String, Object>>) list : List.of();
                if (calls.isEmpty() || round == rounds - 1) {
                    synchronized (session) {
                        session.context.messages.add(AiPromptService.message("user", request.message().trim()));
                        session.context.messages.add(AiPromptService.message("assistant", reply));
                        prompts.rollSummary(session.context, AiPromptService.SUMMARY_STEP,
                                AiPromptService.SUMMARY_LIMIT);
                        if (request.conversationId() != null) {
                            session.conversations.put(request.conversationId(),
                                    List.copyOf(session.context.messages));
                        }
                    }
                    break;
                }
                for (Map<String, Object> call : calls) {
                    String name = String.valueOf(call.getOrDefault("name", ""));
                    Map<String, Object> args = parseArgs(call.get("arguments"));
                    AiToolService.ToolOutcome outcome = invokeTool(user, tools, name, args, ip);
                    Map<String, Object> entry = outcome.audit(name, str(args));
                    synchronized (session) {
                        session.audit.add(entry);
                    }
                }
            }
            // ---- 对话审计与结果汇总 ----
            audit(user, "完成一轮用户侧对话", true, ip);
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("reply", reply);
            out.put("tools", tools.stream().map(PortalTool::name).toList());
            synchronized (session) {
                out.put("audit", List.copyOf(session.audit));
            }
            return out;
        } finally {
            synchronized (session) {
                session.runningRunId = "";
                session.cancelled = false;
            }
        }
    }

    /** 导出当前「入口 + 账号」的可见对话历史与滚动摘要。 */
    public Map<String, Object> history(AiPortalAuthService.PortalIdentity user) {
        requireEngine();
        PortalSession session = sessions.get(sessionKey(user));
        AiPromptService.ContextState state = session == null ? new AiPromptService.ContextState() : session.context;
        synchronized (session == null ? this : session) {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("version", 1);
            out.put("messages", List.copyOf(state.messages));
            out.put("summary", state.summary);
            out.put("covered", state.covered);
            out.put("audit", session == null ? List.of() : List.copyOf(session.audit));
            return out;
        }
    }

    /** 清空当前「入口 + 账号」的对话上下文、滚动摘要与会话归档。 */
    public void reset(AiPortalAuthService.PortalIdentity user) {
        requireEngine();
        PortalSession session = sessions.get(sessionKey(user));
        if (session != null) {
            synchronized (session) {
                session.context.clear();
                session.audit.clear();
                session.conversations.clear();
                session.fingerprint = "";
            }
        }
    }

    /** 请求停止当前入口与账号正在进行的一轮对话。 */
    public void cancel(AiPortalAuthService.PortalIdentity user, String runId) {
        if (runId == null) {
            return;
        }
        PortalSession session = sessions.get(sessionKey(user));
        if (session != null && runId.equals(session.runningRunId)) {
            session.cancelled = true;
        }
    }

    // ---- 只读能力执行 ----

    /** 校验 portal_ 前缀、白名单与登录失效版本后执行只读能力，并记录独立审计。 */
    private AiToolService.ToolOutcome invokeTool(AiPortalAuthService.PortalIdentity user,
                                                 List<PortalTool> tools, String name,
                                                 Map<String, Object> args, String ip) {
        if (name == null || !name.startsWith("portal_")
                || tools.stream().noneMatch(t -> t.name().equals(name))) {
            return AiToolService.ToolOutcome.denied("当前没有这项操作能力");
        }
        AiPortalAuthService.PortalIdentity current;
        try {
            current = portalAuth.reload(user.id(), user.portal(), user.version());
        } catch (ApiError e) {
            return AiToolService.ToolOutcome.denied(e.getMessage());
        }
        try {
            AiToolService.ToolOutcome outcome = executePortalTool(current, name, args);
            audit(current, name, outcome.ok(), ip);
            return outcome;
        } catch (ApiError e) {
            audit(current, name, false, ip);
            return AiToolService.ToolOutcome.explained(e.getMessage());
        } catch (RuntimeException e) {
            audit(current, name, false, ip);
            return AiToolService.ToolOutcome.crashed();
        }
    }

    /** 按白名单分发只读查询；所有归属条件由服务端按当前账号注入。 */
    private AiToolService.ToolOutcome executePortalTool(AiPortalAuthService.PortalIdentity user,
                                                        String name, Map<String, Object> args) {
        Map<String, Object> safe = args == null ? Map.of() : args;
        return switch (name) {
            case "portal_catalog" -> AiToolService.ToolOutcome.success(toolCatalog(safe));
            case "portal_my_paper" -> AiToolService.ToolOutcome.success(toolMyPaper(user));
            case "portal_my_progress" -> AiToolService.ToolOutcome.success(toolMyProgress(user, safe));
            case "portal_my_score" -> AiToolService.ToolOutcome.success(toolMyScore(user));
            case "portal_notice" -> AiToolService.ToolOutcome.success(toolNotice(user, safe));
            case "portal_my_students" -> {
                if (AiPortalAuthService.PORTAL_TEACHER.equals(user.portal())) {
                    yield AiToolService.ToolOutcome.success(toolMyStudents(user, safe));
                }
                yield AiToolService.ToolOutcome.denied("当前没有这项操作能力");
            }
            default -> AiToolService.ToolOutcome.denied("当前没有这项操作能力");
        };
    }

    /** 查询本入口公开的院系、专业、班级与研究方向。 */
    private Map<String, Object> toolCatalog(Map<String, Object> args) {
        String keyword = keywordOf(args);
        int limit = limitOf(args, 10, 20);
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, String> groups = Map.of(
                "departments", "department", "professions", "profession",
                "classes", "class", "directions", "direction"
        );
        for (Map.Entry<String, String> entry : groups.entrySet()) {
            ModelMeta meta = metas.get(entry.getValue());
            if (meta == null) {
                continue;
            }
            Query query = q(entry.getValue());
            if (!keyword.isEmpty()) {
                query.whereValue("name", OperatorType.LIKE, keyword);
            }
            query.orderBy("id", false);
            query.limit = (long) limit;
            out.put(entry.getKey(), selectRows(entry.getValue(), query));
        }
        return out;
    }

    /** 查询当前账号本人论文或本人指导的论文。 */
    private Map<String, Object> toolMyPaper(AiPortalAuthService.PortalIdentity user) {
        String field = AiPortalAuthService.PORTAL_STUDENT.equals(user.portal()) ? "studentId" : "teacherId";
        Query query = q("paper");
        query.whereEq(field, user.profileId().isEmpty() ? user.id() : user.profileId());
        query.orderBy("id", false);
        query.limit = 20L;
        List<Map<String, Object>> papers = selectRows("paper", query);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("papers", papers);
        out.put("total", papers.size());
        out.put("found", !papers.isEmpty());
        return out;
    }

    /** 查询本人相关论文的过程节点与审核意见。 */
    private Map<String, Object> toolMyProgress(AiPortalAuthService.PortalIdentity user, Map<String, Object> args) {
        List<String> paperIds = myPaperIds(user);
        if (paperIds.isEmpty()) {
            return Map.of("nodes", List.of(), "total", 0, "found", false);
        }
        Query query = q("progress");
        query.inValues("paperId", paperIds);
        String stage = str(args.get("stageCode"));
        if (!stage.isEmpty() && stage.length() <= 40 && stage.matches("[A-Z_]+")) {
            query.whereEq("stageCode", stage);
        }
        query.orderBy("stepNo", false);
        query.limit = (long) limitOf(args, 20, 30);
        List<Map<String, Object>> nodes = selectRows("progress", query);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("nodes", nodes);
        out.put("total", nodes.size());
        out.put("found", !nodes.isEmpty());
        return out;
    }

    /** 查询本人相关论文的评分、等级与评定状态。 */
    private Map<String, Object> toolMyScore(AiPortalAuthService.PortalIdentity user) {
        List<String> paperIds = myPaperIds(user);
        if (paperIds.isEmpty()) {
            return Map.of("scores", List.of(), "total", 0, "found", false);
        }
        Query query = q("score");
        query.inValues("paperId", paperIds);
        query.orderBy("id", false);
        query.limit = 30L;
        List<Map<String, Object>> scores = selectRows("score", query);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("scores", scores);
        out.put("total", scores.size());
        out.put("found", !scores.isEmpty());
        return out;
    }

    /** 查看本入口公开公告。 */
    private Map<String, Object> toolNotice(AiPortalAuthService.PortalIdentity user, Map<String, Object> args) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("notices", List.of());
        out.put("total", 0);
        out.put("found", false);
        if (noticeMeta == null) {
            return out;
        }
        Query query = Query.withDialect(noticeMeta, db.dialect());
        String keyword = keywordOf(args);
        if (!keyword.isEmpty() && noticeMeta.field("title") != null) {
            query.whereValue("title", OperatorType.LIKE, keyword);
        }
        if (noticeMeta.field("portal") != null) {
            query.whereEq("portal", user.portal());
        }
        if (noticeMeta.field("createdAt") != null) {
            query.orderBy("createdAt", true);
        } else {
            query.orderBy("id", true);
        }
        query.limit = (long) limitOf(args, 10, 20);
        List<Map<String, Object>> notices = new ArrayList<>();
        for (Map<String, Object> raw : db.selectAll(query)) {
            notices.add(db.toBusinessRow(noticeMeta, raw));
        }
        out.put("notices", notices);
        out.put("total", notices.size());
        out.put("found", !notices.isEmpty());
        return out;
    }

    /** 教师端查询本人所带学生概况，指导关系由登录账号注入。 */
    private Map<String, Object> toolMyStudents(AiPortalAuthService.PortalIdentity user, Map<String, Object> args) {
        Query paperQuery = q("paper");
        paperQuery.whereEq("teacherId", user.profileId().isEmpty() ? user.id() : user.profileId());
        List<String> studentIds = new ArrayList<>();
        for (Map<String, Object> raw : db.selectAll(paperQuery)) {
            String studentId = str(db.toBusinessRow(metas.get("paper"), raw).get("studentId"));
            if (!studentId.isEmpty() && !studentIds.contains(studentId)) {
                studentIds.add(studentId);
            }
        }
        if (studentIds.isEmpty()) {
            return Map.of("students", List.of(), "total", 0, "found", false);
        }
        Query query = q("student");
        query.inValues("id", studentIds);
        String keyword = keywordOf(args);
        if (!keyword.isEmpty()) {
            query.whereValue("name", OperatorType.LIKE, keyword);
        }
        query.orderBy("id", false);
        query.limit = (long) limitOf(args, 20, 30);
        List<Map<String, Object>> students = selectRows("student", query);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("students", students);
        out.put("total", students.size());
        out.put("found", !students.isEmpty());
        return out;
    }

    /** 查询当前账号相关的论文主键列表，最多 30 篇。 */
    private List<String> myPaperIds(AiPortalAuthService.PortalIdentity user) {
        String field = AiPortalAuthService.PORTAL_STUDENT.equals(user.portal()) ? "studentId" : "teacherId";
        Query query = q("paper");
        query.whereEq(field, user.profileId().isEmpty() ? user.id() : user.profileId());
        query.orderBy("id", false);
        query.limit = 30L;
        List<String> out = new ArrayList<>();
        for (Map<String, Object> row : selectRows("paper", query)) {
            if (row.get("id") != null) {
                out.add(str(row.get("id")));
            }
        }
        return out;
    }

    /** 按元数据白名单查询并还原业务字段名。 */
    private List<Map<String, Object>> selectRows(String key, Query query) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> raw : db.selectAll(query)) {
            out.add(db.toBusinessRow(metas.get(key), raw));
        }
        return out;
    }

    /** 构造与当前方言一致的查询。 */
    private Query q(String key) {
        return Query.withDialect(metas.get(key), db.dialect());
    }

    /** 记录用户侧独立审计，不写入管理端审计空间。 */
    private void audit(AiPortalAuthService.PortalIdentity user, String action, boolean success, String ip) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("action", AUDIT_ACTION);
        row.put("model", action);
        row.put("actorId", user.id());
        row.put("detail", "入口：" + user.portal() + "，结果：" + (success ? "成功" : "未成功"));
        row.put("ip", ip == null ? "-" : ip);
        row.put("createdAt", java.time.LocalDateTime.now()
                .format(java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
        try {
            db.insert(metas.get("audit"), row);
        } catch (RuntimeException ignored) {
            // 审计失败不回滚业务查询。
        }
    }

    /** 要求真实引擎已配置，否则降级为业务提示。 */
    private Map<String, Object> requireEngine() {
        if (!available || !Boolean.TRUE.equals(aiService.module().get("enabled"))) {
            throw ApiError.notFound(AiService.UNAVAILABLE);
        }
        Map<String, Object> model = aiService.currentModel();
        if (model == null) {
            throw ApiError.notFound(AiService.UNAVAILABLE);
        }
        return model;
    }

    /** 会话空间键，严格按入口与账号隔离。 */
    private static String sessionKey(AiPortalAuthService.PortalIdentity user) {
        return user.portal() + ":" + user.id();
    }

    /** 组装用户侧稳定区与不稳定区渲染变量。 */
    private static Map<String, Object> variablesOf(AiPortalAuthService.PortalIdentity user,
                                                   List<PortalTool> tools) {
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("assistantName", "智能助手");
        vars.put("userName", user.account());
        vars.put("portalName", portalName(user.portal()));
        vars.put("portalRoleLabel", portalRoleLabel(user));
        vars.put("dataScopeLabel", "仅本人数据");
        vars.put("modelNames", "本入口公开内容、本人论文、过程节点、成绩与公告");
        vars.put("attachmentNames", "无");
        vars.put("toolAccessLabel", "仅查询公开与本人内容");
        vars.put("tools", tools.stream().map(PortalTool::catalogItem).toList());
        return vars;
    }

    /** 入口业务名称。 */
    public static String portalName(String portal) {
        return AiPortalAuthService.PORTAL_TEACHER.equals(portal) ? "教师服务" : "学生服务";
    }

    /** 侧内角色业务名称。 */
    public static String portalRoleLabel(AiPortalAuthService.PortalIdentity user) {
        if (AiPortalAuthService.PORTAL_TEACHER.equals(user.portal())) {
            return "指导教师";
        }
        return "GRADUATED".equals(user.status()) ? "已毕业学生" : "在读学生";
    }

    /** 构造一项用户侧只读能力。 */
    private static PortalTool tool(String name, String guidance, String description, Map<String, Object> schema) {
        Map<String, Object> decorated = new LinkedHashMap<>(schema);
        decorated.put("description", description);
        return new PortalTool(name, guidance, description, decorated);
    }

    /** 读取可选关键字，最长 40 字且不含通配符。 */
    private static String keywordOf(Map<String, Object> args) {
        String raw = str(args.get("keyword")).trim();
        if (raw.isEmpty() || raw.length() > 40 || raw.contains("%") || raw.contains("_")) {
            return "";
        }
        return raw;
    }

    /** 读取条数上限并限制在 1 至给定上界之间。 */
    private static int limitOf(Map<String, Object> args, int fallback, int max) {
        try {
            Object raw = args.get("limit");
            return raw == null ? fallback : Math.min(max, Math.max(1, Integer.parseInt(str(raw).trim())));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    /** 校验 UUID 文本格式，防止路径注入。 */
    public static boolean isUuidText(String raw) {
        return raw != null && raw.matches(
                "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[1-8][0-9a-fA-F]{3}-[89abAB][0-9a-fA-F]{3}-[0-9a-fA-F]{12}");
    }

    /** 解析工具参数文本为映射。 */
    private static Map<String, Object> parseArgs(Object raw) {
        if (raw instanceof Map<?, ?> map) {
            @SuppressWarnings("unchecked")
            Map<String, Object> out = (Map<String, Object>) map;
            return out;
        }
        return Map.of();
    }

    /** 序列化对象为紧凑文本。 */
    private static String str(Object value) {
        if (value == null) {
            return "";
        }
        if (value instanceof Map<?, ?> || value instanceof List<?>) {
            try {
                return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(value);
            } catch (Exception ignored) {
                return String.valueOf(value);
            }
        }
        return String.valueOf(value);
    }
}
