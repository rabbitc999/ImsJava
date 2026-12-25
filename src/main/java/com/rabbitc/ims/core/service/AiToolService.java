package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.ModelPermission;
import com.rabbitc.ims.db.query.Query;
import com.rabbitc.ims.security.DataScope;
import com.rabbitc.ims.security.PermissionSnapshot;
import org.springframework.stereotype.Service;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 业务能力目录与执行门禁：11 个内置业务能力与 4 个宿主辅助能力。
 *
 * <p>工具执行前重新从库加载当前用户、比对令牌版本、校验能力档位与业务权限，
 * 再以该用户身份调用通用数据服务；禁止构造管理员身份。
 * 外部进程能力仅对全部数据范围的超级管理员在最高档位开放，且不能靠伪装工具名绕过。
 */
@Service
public class AiToolService {

    /** 工具循环最大轮数，最后一轮传空能力清单强制最终回复。 */
    public static final int MAX_TOOL_ROUNDS = 8;

    /** 累积式工具权限档位，与业务模型中的档位选项顺序一致。 */
    public enum ToolAccess {
        /** 仅读取。 */
        READ_ONLY("仅读取"),
        /** 可添加。 */
        ADD("可添加"),
        /** 可添加编辑。 */
        ADD_EDIT("可添加编辑"),
        /** 所有权限。 */
        FULL("所有权限");

        /** 界面显示的业务名称。 */
        private final String label;

        /** 构造档位。 */
        ToolAccess(String label) {
            this.label = label;
        }

        /** 返回业务名称。 */
        public String label() {
            return label;
        }

        /** 当前档位是否覆盖所需档位。 */
        public boolean allows(ToolAccess required) {
            return ordinal() >= required.ordinal();
        }

        /** 解析配置中的档位常量名，未知值按最窄档处理。 */
        public static ToolAccess parse(String raw) {
            if (raw == null) {
                return READ_ONLY;
            }
            return switch (raw.trim().toUpperCase(Locale.ROOT)) {
                case "ADD" -> ADD;
                case "ADD_EDIT" -> ADD_EDIT;
                case "FULL" -> FULL;
                default -> READ_ONLY;
            };
        }
    }

    /** 一项可开放能力的定义。 */
    public record ToolDefinition(String name, String guidance, String description,
                                 Map<String, Object> schema, ToolAccess required, boolean fileWrite) {
        /** 生成模型可识别的能力声明，将参数与限制写在描述中。 */
        public Map<String, Object> wire(String provider) {
            Map<String, Object> function = new LinkedHashMap<>();
            function.put("name", name);
            function.put("description", description);
            function.put("parameters", schema);
            if ("anthropic".equalsIgnoreCase(provider)) {
                return function;
            }
            Map<String, Object> wrapped = new LinkedHashMap<>();
            wrapped.put("type", "function");
            wrapped.put("function", function);
            return wrapped;
        }

        /** 生成通用对话协议下的能力声明。 */
        public Map<String, Object> wireOpenAi() {
            return wire("openai");
        }

        /** 供提示词简表使用的摘要视图。 */
        public Map<String, Object> catalogItem() {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("name", name);
            item.put("guidance", guidance);
            item.put("description", description);
            return item;
        }
    }

    /** 工具执行结果，区分「正常执行但业务失败」与「执行中断」。 */
    public record ToolOutcome(boolean ok, Map<String, Object> result, String code, boolean interrupted) {
        /** 成功结果。 */
        public static ToolOutcome success(Object value) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("data", value == null ? Map.of() : value);
            return new ToolOutcome(true, result, null, false);
        }

        /** 正常执行但返回说明性失败，模型应如实转述给用户。 */
        public static ToolOutcome explained(String error) {
            return new ToolOutcome(false, Map.of("error", error), null, false);
        }

        /** 档位或权限拒绝。 */
        public static ToolOutcome denied(String error) {
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("code", "tool_permission_denied");
            result.put("error", error);
            return new ToolOutcome(false, result, "tool_permission_denied", false);
        }

        /** 执行异常中断或超时，不编造结果。 */
        public static ToolOutcome crashed() {
            return new ToolOutcome(false, Map.of("error", "工具执行失败，请稍后重试"), null, true);
        }

        /** 界面事件使用的审计对象。 */
        public Map<String, Object> audit(String name, String arguments) {
            Map<String, Object> inner = new LinkedHashMap<>();
            if (code != null) {
                inner.put("ok", false);
                inner.put("code", code);
                inner.put("error", String.valueOf(result.getOrDefault("error", "")));
            } else {
                inner.put("ok", ok);
                inner.put("result", result);
            }
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("name", name);
            out.put("arguments", arguments);
            out.put("result", inner);
            return out;
        }

        /** 回填给模型的结果文本。 */
        public String feedback() {
            if (interrupted) {
                return "工具执行失败，请稍后重试";
            }
            if (!ok) {
                return String.valueOf(result.getOrDefault("error", "操作未完成"));
            }
            try {
                return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(result);
            } catch (Exception ignored) {
                return String.valueOf(result);
            }
        }
    }

    /** 认证服务，用于工具执行前重新加载用户。 */
    private final AuthService auth;
    /** 通用数据服务，工具始终以重载后的当前用户身份调用。 */
    private final CrudService crud;
    /** 数据库执行器。 */
    private final DbExecutor db;
    /** 元数据权限服务。 */
    private final MetaService metaService;
    /** 审计表元数据。 */
    private final ModelMeta auditMeta;

    /**
     * 构造能力执行服务。
     *
     * @param auth 认证服务
     * @param crud 通用数据服务
     * @param db 数据库执行器
     * @param metaService 元数据权限服务
     */
    public AiToolService(AuthService auth, CrudService crud, DbExecutor db, MetaService metaService) {
        this.auth = auth;
        this.crud = crud;
        this.db = db;
        this.metaService = metaService;
        this.auditMeta = crud.registry().get("auditLog");
    }

    /** 返回 11 个内置业务能力与 4 个宿主辅助能力定义。 */
    public static List<ToolDefinition> builtinTools() {
        List<ToolDefinition> out = new ArrayList<>();
        out.add(tool("assistant_reply", "发送阶段回复并继续处理",
                "向用户发送一条阶段回复并继续当前工作，不结束本轮。参数 text 为必填的非空回复文字；不要与最终回复重复。",
                schema(Map.of("text", Map.of("type", "string", "minLength", 1)), List.of("text")),
                ToolAccess.READ_ONLY, false));
        out.add(tool("assistant_end", "结束本轮对话",
                "在任务完成或需要用户补充信息时结束本轮；不传任何参数，调用前应先发送最终回复。",
                emptySchema(), ToolAccess.READ_ONLY, false));
        out.add(tool("skill_list", "查看可用的操作手册",
                "列出当前已加载的操作手册名称；不传参数。",
                emptySchema(), ToolAccess.READ_ONLY, false));
        out.add(tool("skill_activate", "切换当前使用的操作手册",
                "按名称激活已加载的操作手册，传入空名称可取消激活；只能使用 skill_list 返回的名称。参数 name 为必填字符串，最大 64 字。",
                schema(Map.of("name", Map.of("type", "string", "maxLength", 64)), List.of("name")),
                ToolAccess.READ_ONLY, false));
        out.add(tool("ims_list_models", "查看可访问的业务对象",
                "列出当前账号有权查看的业务对象名称与标识；不传参数。新增或修改记录前可用它确认对象标识。",
                emptySchema(), ToolAccess.READ_ONLY, false));
        out.add(tool("ims_model_schema", "查看业务对象的字段结构",
                "获取指定业务对象的字段定义、必填项与可选值。参数 model 为必填的业务对象标识，应来自 ims_list_models；修改或新增前必须先调用。",
                schema(Map.of("model", Map.of("type", "string")), List.of("model")),
                ToolAccess.READ_ONLY, false));
        out.add(tool("ims_query", "分页查询业务记录",
                "分页查询业务记录，结果只含当前账号可见的数据。参数 model 必填；keyword 可选，用于按关键字筛选；page 从 1 开始；size 为 1–50。",
                schema(Map.of("model", Map.of("type", "string"), "keyword", Map.of("type", "string"),
                        "page", Map.of("type", "integer", "minimum", 1),
                        "size", Map.of("type", "integer", "minimum", 1, "maximum", 50)), List.of("model")),
                ToolAccess.READ_ONLY, false));
        out.add(tool("ims_get", "按主键读取单条记录",
                "按主键读取一条业务记录。参数 model 与 id 均为必填；id 必须是字符串形式的真实主键，不得编造，查不到时如实说明。",
                schema(Map.of("model", Map.of("type", "string"), "id", Map.of("type", "string")),
                        List.of("model", "id")), ToolAccess.READ_ONLY, false));
        out.add(tool("ims_stats", "统计各业务对象可见条数",
                "统计当前账号在各业务对象中可见的记录条数；不传参数，仅作汇总，不替代分页查询。",
                emptySchema(), ToolAccess.READ_ONLY, false));
        out.add(tool("ims_create", "新增业务记录",
                "新增一条业务记录。参数 model 必填，values 为必填的字段对象，字段名必须来自 ims_model_schema；仅传入有权限写入的字段，新增后应回读确认。",
                schema(Map.of("model", Map.of("type", "string"), "values", Map.of("type", "object")),
                        List.of("model", "values")), ToolAccess.ADD, false));
        out.add(tool("ims_upload_text_file", "生成私有文本文件",
                "把用户明确要求保存的文字内容生成当前账号私有的下载文件。参数 name 与 text 必填，text 须为 1–65536 字节的纯文本；本轮须开启文件写入。",
                schema(Map.of("name", Map.of("type", "string"), "text", Map.of("type", "string")),
                        List.of("name", "text")), ToolAccess.ADD, true));
        out.add(tool("ims_attach_record_file", "关联本轮附件到工单或资产",
                "把本轮上传的附件关联到指定工单或资产，并可同时更新记录字段。参数 model 仅可为 ticket 或 asset，recordId、fileId 必填；fileId 必须来自本轮附件；传入非空 values 时需「可添加编辑」档位且本轮开启文件写入。",
                schema(Map.of("model", Map.of("type", "string", "enum", List.of("ticket", "asset")),
                        "recordId", Map.of("type", "string"), "fileId", Map.of("type", "string"),
                        "values", Map.of("type", "object")), List.of("model", "recordId", "fileId")),
                ToolAccess.ADD, true));
        out.add(tool("ims_update", "按主键修改业务记录",
                "按主键修改业务记录，只更新 values 中出现的字段。参数 model、id、values 必填；字段名须来自 ims_model_schema，修改前应确认记录存在且有编辑权限，改完应回读确认。",
                schema(Map.of("model", Map.of("type", "string"), "id", Map.of("type", "string"),
                        "values", Map.of("type", "object")), List.of("model", "id", "values")),
                ToolAccess.ADD_EDIT, false));
        out.add(tool("ims_update_my_avatar", "更新当前账号头像",
                "使用本轮上传的图片更新当前账号头像。参数 id 必填，指向本轮 5MB 以内的 PNG、JPEG、WebP 或 GIF 图片；本轮须开启文件写入。",
                schema(Map.of("id", Map.of("type", "string")), List.of("id")),
                ToolAccess.ADD_EDIT, true));
        out.add(tool("ims_delete", "按主键删除业务记录",
                "按主键删除一条业务记录。参数 model 与 id 必填；必须在用户二次确认且当前账号具备删除权限后才可调用，需「所有权限」档位，删除操作不可撤销。",
                schema(Map.of("model", Map.of("type", "string"), "id", Map.of("type", "string")),
                        List.of("model", "id")), ToolAccess.FULL, false));
        return out;
    }

    /** 返回宿主内置能力所需的最低档位。 */
    public static ToolAccess requiredAccess(String name) {
        for (ToolDefinition definition : builtinTools()) {
            if (definition.name().equals(name)) {
                return definition.required();
            }
        }
        return ToolAccess.FULL;
    }

    /** 档位门禁纯判定，返回业务语言拒绝原因；外部能力仅允许全部数据范围的超级管理员在最高档使用。 */
    public static String checkTier(ToolAccess access, ToolAccess required, boolean external,
                                   boolean allowFileWrites, boolean needsFileWrite, boolean superAll) {
        if (needsFileWrite && !allowFileWrites) {
            return "本轮未授权文件写入，操作已拦截";
        }
        if (external) {
            if (access != ToolAccess.FULL || !superAll) {
                return "外部服务仅允许全部数据范围的超级管理员在所有权限下使用";
            }
            return null;
        }
        if (!access.allows(required)) {
            return "操作已拦截。当前 AI 权限为「" + access.label() + "」，此操作需要「" + required.label() + "」";
        }
        return null;
    }

    /** 校验能力名合法性，仅允许字母、数字与下划线且首字符为字母。 */
    public static boolean isToolName(String name) {
        if (name == null || name.isEmpty() || !Character.isLetter(name.charAt(0))) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '_')) {
                return false;
            }
        }
        return true;
    }

    /** 按当前档位与外部能力启用状态筛选可见能力清单。 */
    public List<ToolDefinition> visibleTools(ToolAccess access, boolean externalEnabled,
                                             boolean superAll, List<ToolDefinition> externalTools) {
        List<ToolDefinition> out = new ArrayList<>();
        Set<String> names = new java.util.HashSet<>();
        for (ToolDefinition definition : builtinTools()) {
            if (access.allows(definition.required()) && names.add(definition.name())) {
                out.add(definition);
            }
        }
        if (externalEnabled && access == ToolAccess.FULL && superAll && externalTools != null) {
            for (ToolDefinition definition : externalTools) {
                if (isExternal(definition) && names.add(definition.name())) {
                    out.add(definition);
                }
            }
        }
        return out;
    }

    /** 判断能力定义是否来自外部服务。 */
    public static boolean isExternal(ToolDefinition definition) {
        return definition != null && !isBuiltin(definition.name());
    }

    /** 判断名称是否为宿主内置能力。 */
    public static boolean isBuiltin(String name) {
        for (ToolDefinition definition : builtinTools()) {
            if (definition.name().equals(name)) {
                return true;
            }
        }
        return false;
    }

    // ---- 执行门禁与业务调用 ----

    /**
     * 以当前用户身份执行一项能力：重新加载用户、核对令牌版本、校验档位与业务权限。
     *
     * @param name 能力名称
     * @param args 调用参数
     * @param current 请求进入时的权限快照
     * @param expectedVersion 请求令牌版本号
     * @param access 本轮工具档位
     * @param allowFileWrites 本轮是否授权文件写入
     * @return 执行结果
     */
    public ToolOutcome execute(String name, Map<String, Object> args, PermissionSnapshot current,
                               long expectedVersion, ToolAccess access, boolean allowFileWrites) {
        Map<String, Object> safeArgs = args == null ? Map.of() : args;
        String arguments = safeJson(safeArgs);
        if (name == null || name.isEmpty() || !isToolName(name)) {
            return auditAndReturn(name, arguments, current, ToolOutcome.denied("当前没有这项操作能力"));
        }
        PermissionSnapshot reloaded;
        try {
            reloaded = auth.load(current.uid());
        } catch (ApiError e) {
            return auditAndReturn(name, arguments, current, ToolOutcome.denied(e.getMessage()));
        }
        if (reloaded.version() != expectedVersion || !reloaded.isAdminSide()) {
            return auditAndReturn(name, arguments, reloaded,
                    ToolOutcome.denied("登录状态已失效，请重新登录"));
        }
        boolean external = !isBuiltin(name);
        boolean superAll = reloaded.levelGranted(ModelPermission.SUPER_ADMIN)
                && reloaded.dataScope() == DataScope.ALL;
        ToolAccess required = external ? ToolAccess.FULL : requiredAccess(name);
        boolean needsFileWrite = "ims_upload_text_file".equals(name)
                || "ims_update_my_avatar".equals(name)
                || ("ims_attach_record_file".equals(name) && !asMap(safeArgs.get("values")).isEmpty());
        String denial = checkTier(access, required, external, allowFileWrites, needsFileWrite, superAll);
        if (denial != null) {
            return auditAndReturn(name, arguments, reloaded, ToolOutcome.denied(denial));
        }
        if (external) {
            // 外部进程工具仅由受控配置装配，当前部署未开放任意命令执行。
            return auditAndReturn(name, arguments, reloaded, ToolOutcome.explained("外部服务暂未开放"));
        }
        try {
            return auditAndReturn(name, arguments, reloaded, executeBuiltin(reloaded, name, safeArgs));
        } catch (ApiError e) {
            return auditAndReturn(name, arguments, reloaded, ToolOutcome.explained(e.getMessage()));
        } catch (RuntimeException e) {
            return auditAndReturn(name, arguments, reloaded, ToolOutcome.crashed());
        }
    }

    /** 以重载后的当前用户身份调用通用数据服务，不构造任何管理员身份。 */
    private ToolOutcome executeBuiltin(PermissionSnapshot user, String name, Map<String, Object> args) {
        // ---- 会话控制、操作手册与模型导航能力 ----
        return switch (name) {
            case "assistant_reply" -> {
                String text = str(args.get("text"));
                if (text.isBlank()) {
                    yield ToolOutcome.explained("请填写回复内容");
                }
                yield ToolOutcome.success(Map.of("text", text));
            }
            case "assistant_end" -> ToolOutcome.success(Map.of("ended", true));
            case "skill_list" -> ToolOutcome.success(Map.of("items", List.of()));
            case "skill_activate" -> ToolOutcome.success(Map.of("name", str(args.get("name"))));
            case "ims_list_models" -> ToolOutcome.success(navOf(user));
            // ---- 业务对象字段结构读取 ----
            case "ims_model_schema" -> {
                String key = str(args.get("model"));
                ModelMeta meta = crud.registry().get(key);
                if (meta == null || !metaService.canView(user, meta, key)) {
                    yield ToolOutcome.explained("业务对象不存在或无权访问");
                }
                List<Map<String, Object>> fields = new ArrayList<>();
                for (var field : meta.columnFields()) {
                    Map<String, Object> item = new LinkedHashMap<>();
                    item.put("name", field.name);
                    item.put("text", field.text);
                    item.put("required", field.validator.notNull);
                    item.put("maxLength", field.maxLength());
                    fields.add(item);
                }
                yield ToolOutcome.success(Map.of("model", key, "name", meta.name, "fields", fields));
            }
            // ---- 只读分页查询、单条读取与条数统计 ----
            case "ims_query" -> {
                String key = str(args.get("model"));
                if (key.isBlank()) {
                    yield ToolOutcome.explained("请指定业务对象");
                }
                Map<String, String> params = new LinkedHashMap<>();
                if (args.get("keyword") != null) {
                    params.put("kw", str(args.get("keyword")));
                }
                if (args.get("page") != null) {
                    params.put("page", str(args.get("page")));
                }
                if (args.get("size") != null) {
                    params.put("size", String.valueOf(Math.min(50, Math.max(1, intOf(args.get("size"), 20)))));
                }
                yield ToolOutcome.success(crud.page(user, key, params));
            }
            case "ims_get" -> {
                String key = str(args.get("model"));
                String id = str(args.get("id"));
                if (key.isBlank() || id.isBlank()) {
                    yield ToolOutcome.explained("请指定业务对象与记录编号");
                }
                yield ToolOutcome.success(crud.get(user, key, id));
            }
            case "ims_stats" -> {
                Map<String, Object> stats = new LinkedHashMap<>();
                for (String key : crud.registry().exposedKeys()) {
                    long count = crud.count(user, key);
                    if (count > 0) {
                        stats.put(key, count);
                    }
                }
                yield ToolOutcome.success(stats);
            }
            // ---- 记录新增、修改与删除能力 ----
            case "ims_create" -> {
                String key = str(args.get("model"));
                Map<String, Object> values = asMap(args.get("values"));
                if (key.isBlank() || values.isEmpty()) {
                    yield ToolOutcome.explained("请指定业务对象与写入字段");
                }
                yield ToolOutcome.success(crud.create(user, key, values));
            }
            case "ims_update" -> {
                String key = str(args.get("model"));
                String id = str(args.get("id"));
                Map<String, Object> values = asMap(args.get("values"));
                if (key.isBlank() || id.isBlank() || values.isEmpty()) {
                    yield ToolOutcome.explained("请指定业务对象、记录编号与写入字段");
                }
                yield ToolOutcome.success(crud.update(user, key, id, values));
            }
            case "ims_delete" -> {
                String key = str(args.get("model"));
                String id = str(args.get("id"));
                if (key.isBlank() || id.isBlank()) {
                    yield ToolOutcome.explained("请指定业务对象与记录编号");
                }
                crud.delete(user, key, id);
                yield ToolOutcome.success(Map.of("deleted", true, "id", id));
            }
            // ---- 未开放文件能力与未知能力兜底 ----
            case "ims_upload_text_file", "ims_attach_record_file", "ims_update_my_avatar" ->
                    ToolOutcome.explained("本轮未开放文件处理，请通过页面对应功能办理");
            default -> ToolOutcome.explained("当前没有这项操作能力");
        };
    }

    /** 记录能力执行审计与管理端可见导航节点。 */
    private ToolOutcome auditAndReturn(String name, String arguments, PermissionSnapshot user, ToolOutcome outcome) {
        if (auditMeta != null) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("action", "智能助手操作");
            row.put("model", name == null ? "" : name);
            row.put("actorId", user == null ? "" : user.uid());
            row.put("detail", "能力：" + (name == null ? "" : name) + "，结果：" + (outcome.ok() ? "成功" : "未成功"));
            row.put("ip", "-");
            row.put("createdAt", LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss")));
            try {
                db.insert(auditMeta, row);
            } catch (RuntimeException ignored) {
                // 审计失败不回滚业务操作。
            }
        }
        return outcome;
    }

    /** 组装当前用户可见的模型导航列表。 */
    private List<Map<String, Object>> navOf(PermissionSnapshot user) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (String key : crud.registry().exposedKeys()) {
            ModelMeta meta = crud.registry().get(key);
            if (meta != null && metaService.canView(user, meta, key)) {
                out.add(Map.of("key", key, "name", meta.name));
            }
        }
        return out;
    }

    /** 构造参数结构。 */
    private static Map<String, Object> schema(Map<String, Object> properties, List<String> required) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("type", "object");
        out.put("properties", properties);
        out.put("required", required);
        out.put("additionalProperties", false);
        return out;
    }

    /** 构造无参能力结构。 */
    private static Map<String, Object> emptySchema() {
        return schema(Map.of(), List.of());
    }

    /** 构造一项能力定义。 */
    private static ToolDefinition tool(String name, String guidance, String description,
                                       Map<String, Object> schema, ToolAccess required, boolean fileWrite) {
        return new ToolDefinition(name, guidance, description, schema, required, fileWrite);
    }

    /** 安全读取字符串。 */
    private static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 安全读取整数。 */
    private static int intOf(Object value, int fallback) {
        try {
            return Integer.parseInt(str(value).trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    /** 安全转为字符串映射。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value) {
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    /** 序列化为 JSON 文本，失败时返回空对象。 */
    private static String safeJson(Object value) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(value);
        } catch (Exception ignored) {
            return "{}";
        }
    }
}
