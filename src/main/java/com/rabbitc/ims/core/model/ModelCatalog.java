package com.rabbitc.ims.core.model;

import com.rabbitc.ims.common.meta.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 全部业务模型元数据的唯一真相源，逐项翻译自 Rust 侧 #[model] / #[field] 声明。
 * 表名、列名、权限、枚举选项与校验规则均来自这里，业务代码不得硬编码。
 */
public final class ModelCatalog {

    /** 模型 key → 元数据的只读索引。 */
    private static final Map<String, ModelMeta> BY_KEY = new LinkedHashMap<>();

    /** 工具类不允许实例化。 */
    private ModelCatalog() {}

    /** 构造字段校验规则；未声明任何约束时应直接传 Validator.NONE。 */
    private static Validator v(boolean notNull, String notNullMsg, int min, int max,
                               String lengthMsg, String pattern, String patternMsg) {
        return new Validator(notNull, notNullMsg, min, max, lengthMsg, pattern, patternMsg);
    }

    /** 构造字段定义，参数顺序与 Rust 侧 FieldDef 完全对齐。 */
    private static FieldDef f(String name, String column, String text, FieldType ty, RustType rust,
                              int order, int lookPerm, int editPerm, String byModel, String byEnum,
                              SqlFunction function, boolean useRelatedFk, boolean fixed,
                              boolean visible, Validator validator) {
        return new FieldDef(name, column, text, ty, order, fixed, visible, lookPerm, editPerm,
                rust, byModel, byEnum == null ? null : EnumOptions.of(byEnum), function,
                useRelatedFk, validator);
    }

    /** 静态登记全部模型元数据。 */
    static {
        /** 登记模型：MCP 服务（MCP 服务）。 */
        register(new ModelMeta(
                "aiMcpServer", "MCP 服务", "ai_mcp_server", "fa-plug", "${name}",
                ModelPermission.ADMIN, ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, "", "", "",
                List.of(
            f("id", "mcp_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("name", "mcp_name", "名称", FieldType.STRING, RustType.STR, 2, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(true, "名称不能为空", 0, 64, "名称最长 64 个字符", "", "")),
            f("prefix", "prefix_name", "工具前缀", FieldType.STRING, RustType.STR, 3, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(true, "前缀不能为空", 0, 0, "", "", "")),
            f("command", "command_line", "启动命令", FieldType.STRING, RustType.STR, 4, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(true, "启动命令不能为空", 0, 200, "启动命令最长 200 个字符", "", "")),
            f("timeoutMs", "timeout_ms", "超时(ms)", FieldType.NUMBER, RustType.INT, 5, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("enabled", "enabled", "启用", FieldType.BOOLEAN, RustType.BOOL, 6, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("remark", "remark", "备注", FieldType.STRING, RustType.STR, 7, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("updatedAt", "updated_at", "更新时间", FieldType.DATE, RustType.DATE_TIME, 8, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, false, Validator.NONE)
                )));
        /** 登记模型：AI 模型（AI 模型）。 */
        register(new ModelMeta(
                "aiModel", "AI 模型", "ai_model", "fa-user-friends", "${name}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "id", "id", FieldType.MODEL_ID, RustType.STR, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("name", "display_name", "name", FieldType.STRING, RustType.STR, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("modelId", "model_id", "modelId", FieldType.STRING, RustType.STR, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("provider", "provider", "provider", FieldType.STRING, RustType.STR, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("baseUrl", "base_url", "baseUrl", FieldType.STRING, RustType.STR, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("encryptedKey", "encrypted_key", "encryptedKey", FieldType.IMAGE, RustType.BYTES, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("keyName", "key_name", "keyName", FieldType.STRING, RustType.STR, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("keyAccess", "key_access", "keyAccess", FieldType.IMAGE, RustType.BYTES, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("revision", "config_revision", "revision", FieldType.STRING, RustType.STR, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("enabled", "enabled", "enabled", FieldType.BOOLEAN, RustType.BOOL, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("vision", "vision", "vision", FieldType.BOOLEAN, RustType.BOOL, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("allowTools", "allow_tools", "allowTools", FieldType.BOOLEAN, RustType.BOOL, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("maxToolAccess", "max_tool_access", "maxToolAccess", FieldType.ENUM, RustType.ENUM, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, "ToolAccess", null, false, false, true, Validator.NONE),
            f("minLevel", "min_level", "minLevel", FieldType.NUMBER, RustType.INT, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE)
                )));
        /** 登记模型：Skill（Skill）。 */
        register(new ModelMeta(
                "aiSkill", "Skill", "ai_skill", "fa-book", "${name}",
                ModelPermission.ADMIN, ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, "", "", "",
                List.of(
            f("id", "skill_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("name", "skill_name", "名称", FieldType.STRING, RustType.STR, 2, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(true, "名称不能为空", 0, 0, "", "", "")),
            f("directory", "directory", "目录", FieldType.STRING, RustType.STR, 3, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(true, "目录不能为空", 0, 0, "", "", "")),
            f("enabled", "enabled", "加载", FieldType.BOOLEAN, RustType.BOOL, 4, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("autoActivate", "auto_activate", "自动激活", FieldType.BOOLEAN, RustType.BOOL, 5, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("remark", "remark", "备注", FieldType.STRING, RustType.STR, 6, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("updatedAt", "updated_at", "更新时间", FieldType.DATE, RustType.DATE_TIME, 7, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, false, Validator.NONE)
                )));
        /** 登记模型：资产（资产）。 */
        register(new ModelMeta(
                "asset", "资产", "ims_asset", "fa-box", "${name}",
                ModelPermission.LEAST, ModelPermission.NORMAL, ModelPermission.ADMIN, "", "", "",
                List.of(
            f("id", "asset_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("code", "asset_code", "资产编号", FieldType.STRING, RustType.STR, 2, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "资产编号不能为空", 0, 32, "资产编号最长 32 个字符", "", "")),
            f("name", "asset_name", "名称", FieldType.STRING, RustType.STR, 3, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "资产名称不能为空", 0, 0, "", "", "")),
            f("category", "category", "分类", FieldType.ENUM, RustType.ENUM, 4, ModelPermission.LEAST, ModelPermission.NORMAL, null, "AssetCategory", null, false, false, true, Validator.NONE),
            f("deptId", "dept_id", "所属部门", FieldType.ASSOCIATION_ID, RustType.STR, 5, ModelPermission.LEAST, ModelPermission.NORMAL, "department", null, null, false, false, true, Validator.NONE),
            f("dept", "dept_id", "所属部门", FieldType.ASSOCIATION_MODEL, RustType.STR, 6, ModelPermission.LEAST, ModelPermission.NORMAL, "department", null, null, false, false, true, Validator.NONE),
            f("keeperId", "keeper_id", "保管人", FieldType.ASSOCIATION_ID, RustType.STR, 7, ModelPermission.LEAST, ModelPermission.NORMAL, "employee", null, null, false, false, true, Validator.NONE),
            f("keeper", "keeper_id", "保管人", FieldType.ASSOCIATION_MODEL, RustType.STR, 8, ModelPermission.LEAST, ModelPermission.NORMAL, "employee", null, null, false, false, true, Validator.NONE),
            f("price", "price", "金额", FieldType.NUMBER, RustType.DECIMAL, 9, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("purchaseDate", "purchase_date", "购置日期", FieldType.DATE, RustType.DATE, 10, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("status", "asset_status", "状态", FieldType.ENUM, RustType.ENUM, 11, ModelPermission.LEAST, ModelPermission.NORMAL, null, "AssetStatus", null, false, false, true, Validator.NONE),
            f("createBy", "create_by", "创建人", FieldType.NUMBER, RustType.STR, 20, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, false, Validator.NONE),
            f("createdAt", "created_at", "创建时间", FieldType.DATE, RustType.DATE_TIME, 21, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, false, Validator.NONE)
                )));
        /** 登记模型：审计日志（审计日志）。 */
        register(new ModelMeta(
                "auditLog", "审计日志", "sys_audit_log", "fa-history", "${action}",
                ModelPermission.ADMIN, ModelPermission.FORBIDDEN, ModelPermission.SUPER_ADMIN, "system:audit:view", "", "system:audit:delete",
                List.of(
            f("id", "log_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.ADMIN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("actorId", "actor_id", "操作人ID", FieldType.NUMBER, RustType.STR, 2, ModelPermission.ADMIN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("actorName", "actor_name", "操作人", FieldType.STRING, RustType.STR, 3, ModelPermission.ADMIN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("action", "action_name", "动作", FieldType.STRING, RustType.STR, 4, ModelPermission.ADMIN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("model", "model_name", "模型", FieldType.STRING, RustType.STR, 5, ModelPermission.ADMIN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("targetId", "target_id", "记录ID", FieldType.STRING, RustType.STR, 6, ModelPermission.ADMIN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("detail", "detail", "详情", FieldType.STRING, RustType.STR, 7, ModelPermission.ADMIN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("ip", "ip", "来源", FieldType.STRING, RustType.STR, 8, ModelPermission.ADMIN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("createdAt", "created_at", "时间", FieldType.DATE, RustType.DATE_TIME, 9, ModelPermission.ADMIN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE)
                )));
        /** 登记模型：业务事件（业务事件）。 */
        register(new ModelMeta(
                "businessEvent", "业务事件", "sys_business_event", "fa-user-friends", "${name}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "event_id", "id", FieldType.MODEL_ID, RustType.STR, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("model", "model_key", "model", FieldType.STRING, RustType.STR, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("action", "event_action", "action", FieldType.STRING, RustType.STR, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("recordId", "record_id", "recordId", FieldType.STRING, RustType.STR, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("occurredAt", "occurred_at", "occurredAt", FieldType.DATE, RustType.DATE_TIME, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE)
                )));
        /** 登记模型：部门（部门）。 */
        register(new ModelMeta(
                "department", "部门", "ims_department", "fa-sitemap", "${name}",
                ModelPermission.LEAST, ModelPermission.NORMAL, ModelPermission.ADMIN, "", "", "",
                List.of(
            f("id", "dept_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("code", "dept_code", "编码", FieldType.STRING, RustType.STR, 2, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "部门编码不能为空", 2, 32, "部门编码长度需在 2–32 之间", "", "")),
            f("name", "dept_name", "名称", FieldType.STRING, RustType.STR, 3, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "部门名称不能为空", 0, 64, "部门名称最长 64 个字符", "", "")),
            f("leader", "leader", "负责人", FieldType.STRING, RustType.STR, 4, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("phone", "phone", "联系电话", FieldType.STRING, RustType.STR, 5, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("sortNo", "sort_no", "排序", FieldType.NUMBER, RustType.INT, 6, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("employeeCount", "employee_id", "人数", FieldType.AGGREGATION, RustType.LONG, 7, ModelPermission.LEAST, ModelPermission.NORMAL, "employee", null, SqlFunction.COUNT, true, false, true, Validator.NONE),
            f("assetCount", "asset_id", "资产数", FieldType.AGGREGATION, RustType.LONG, 8, ModelPermission.LEAST, ModelPermission.NORMAL, "asset", null, SqlFunction.COUNT, true, false, true, Validator.NONE),
            f("remark", "remark", "备注", FieldType.STRING, RustType.STR, 9, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE)
                )));
        /** 登记模型：毕业院系（毕业院系）。 */
        register(new ModelMeta(
                "disDepartment", "毕业院系", "dis_department", "fa-sitemap", "${name}",
                ModelPermission.LEAST, ModelPermission.NORMAL, ModelPermission.ADMIN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("name", "name", "院系名称", FieldType.STRING, RustType.STR, 2, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "", 0, 64, "", "", "")),
            f("remark", "remark", "说明", FieldType.STRING, RustType.STR, 3, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 255, "", "", ""))
                )));
        /** 登记模型：毕业专业（毕业专业）。 */
        register(new ModelMeta(
                "disProfession", "毕业专业", "dis_profession", "fa-book", "${name}",
                ModelPermission.LEAST, ModelPermission.NORMAL, ModelPermission.ADMIN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("departmentId", "department_id", "所属院系", FieldType.STRING, RustType.STR, 2, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "", 0, 0, "", "", "")),
            f("name", "name", "专业名称", FieldType.STRING, RustType.STR, 3, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "", 0, 64, "", "", ""))
                )));
        /** 登记模型：毕业班级（毕业班级）。 */
        register(new ModelMeta(
                "disClass", "毕业班级", "dis_class", "fa-users", "${name}",
                ModelPermission.LEAST, ModelPermission.NORMAL, ModelPermission.ADMIN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("name", "name", "班级名称", FieldType.STRING, RustType.STR, 2, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "", 0, 64, "", "", "")),
            f("professionId", "profession_id", "所属专业", FieldType.STRING, RustType.STR, 3, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "", 0, 0, "", "", "")),
            f("departmentId", "department_id", "所属院系", FieldType.STRING, RustType.STR, 4, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "", 0, 0, "", "", "")),
            f("durationYears", "duration_years", "学制(年)", FieldType.NUMBER, RustType.INT, 5, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("cohort", "cohort", "届别", FieldType.NUMBER, RustType.INT, 6, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("classType", "class_type", "招生类型", FieldType.STRING, RustType.STR, 7, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 32, "", "", "")),
            f("grade", "grade", "入学年级", FieldType.NUMBER, RustType.INT, 8, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE)
                )));
        /** 登记模型：研究方向（研究方向）。 */
        register(new ModelMeta(
                "disDirection", "研究方向", "dis_direction", "fa-compass", "${name}",
                ModelPermission.LEAST, ModelPermission.NORMAL, ModelPermission.ADMIN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("name", "name", "方向名称", FieldType.STRING, RustType.STR, 2, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "", 0, 64, "", "", ""))
                )));
        /** 登记模型：毕业指导教师（毕业指导教师）。 */
        register(new ModelMeta(
                "disTeacher", "毕业指导教师", "dis_teacher", "fa-chalkboard-teacher", "${name}",
                ModelPermission.LEAST, ModelPermission.NORMAL, ModelPermission.ADMIN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("teacherNo", "teacher_no", "教师工号", FieldType.STRING, RustType.STR, 2, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "", 0, 32, "", "", "")),
            f("name", "name", "姓名", FieldType.STRING, RustType.STR, 3, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "", 0, 32, "", "", "")),
            f("gender", "gender", "性别", FieldType.STRING, RustType.STR, 4, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 8, "", "", "")),
            f("status", "status", "状态", FieldType.STRING, RustType.STR, 5, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 32, "", "", "")),
            f("post", "post", "职称", FieldType.STRING, RustType.STR, 6, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 32, "", "", "")),
            f("education", "education", "学历", FieldType.STRING, RustType.STR, 7, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 32, "", "", "")),
            f("qq", "qq", "QQ", FieldType.STRING, RustType.STR, 8, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 32, "", "", "")),
            f("wechat", "wechat", "微信", FieldType.STRING, RustType.STR, 9, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 64, "", "", "")),
            f("phone", "phone", "联系电话", FieldType.STRING, RustType.STR, 10, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 32, "", "", "")),
            f("detail", "detail", "备注", FieldType.STRING, RustType.STR, 11, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 255, "", "", "")),
            f("advisorCapacity", "advisor_capacity", "指导名额", FieldType.NUMBER, RustType.INT, 12, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 1000, "", "", "")),
            f("defenseCapacity", "defense_capacity", "答辩名额", FieldType.NUMBER, RustType.INT, 13, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 1000, "", "", ""))
                )));
        /** 登记模型：毕业学生（毕业学生）。 */
        register(new ModelMeta(
                "disStudent", "毕业学生", "dis_student", "fa-user-graduate", "${name}",
                ModelPermission.LEAST, ModelPermission.NORMAL, ModelPermission.ADMIN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("classId", "class_id", "所属班级", FieldType.STRING, RustType.STR, 2, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "", 0, 0, "", "", "")),
            f("name", "name", "姓名", FieldType.STRING, RustType.STR, 3, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "", 0, 32, "", "", "")),
            f("gender", "gender", "性别", FieldType.STRING, RustType.STR, 4, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 8, "", "", "")),
            f("studentNo", "student_no", "学号", FieldType.STRING, RustType.STR, 5, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "", 0, 32, "", "", "")),
            f("cohort", "cohort", "届别", FieldType.NUMBER, RustType.INT, 6, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("status", "status", "学籍状态", FieldType.STRING, RustType.STR, 7, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 32, "", "", "")),
            f("teacherId", "teacher_id", "指导教师", FieldType.STRING, RustType.STR, 8, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("detail", "detail", "备注", FieldType.STRING, RustType.STR, 9, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 255, "", "", "")),
            f("grade", "grade", "入学年级", FieldType.NUMBER, RustType.INT, 10, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("preferredTeacherId", "preferred_teacher_id", "意向指导老师", FieldType.STRING, RustType.STR, 11, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 255, "", "", ""))
                )));
        /** 登记模型：毕业论文（毕业论文）。 */
        register(new ModelMeta(
                "disPaper", "毕业论文", "dis_paper", "fa-file-alt", "${title}",
                ModelPermission.LEAST, ModelPermission.NORMAL, ModelPermission.ADMIN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("studentId", "student_id", "学生", FieldType.STRING, RustType.STR, 2, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "", 0, 0, "", "", "")),
            f("teacherId", "teacher_id", "指导教师", FieldType.STRING, RustType.STR, 3, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "", 0, 0, "", "", "")),
            f("cohort", "cohort", "届别", FieldType.NUMBER, RustType.INT, 4, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("departmentId", "department_id", "所属院系", FieldType.STRING, RustType.STR, 5, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "", 0, 0, "", "", "")),
            f("title", "title", "论文题目", FieldType.STRING, RustType.STR, 6, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "", 0, 255, "", "", "")),
            f("nature", "nature", "课题性质", FieldType.STRING, RustType.STR, 7, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 32, "", "", "")),
            f("paperType", "type", "课题类型", FieldType.STRING, RustType.STR, 8, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 32, "", "", "")),
            f("source", "source", "课题来源", FieldType.STRING, RustType.STR, 9, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 32, "", "", "")),
            f("difficulty", "difficulty", "难度", FieldType.STRING, RustType.STR, 10, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 32, "", "", "")),
            f("currentStage", "current_stage", "当前阶段", FieldType.STRING, RustType.STR, 11, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 64, "", "", "")),
            f("defenseTeacherId", "defense_teacher_id", "答辩老师", FieldType.STRING, RustType.STR, 12, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 255, "", "", ""))
                )));
        /** 登记模型：教师研究方向（教师研究方向）。 */
        register(new ModelMeta(
                "disTeacherDirection", "教师研究方向", "dis_teacher_direction", "fa-link", "${id}",
                ModelPermission.ADMIN, ModelPermission.ADMIN, ModelPermission.ADMIN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, false, Validator.NONE),
            f("teacherId", "teacher_id", "教师", FieldType.STRING, RustType.STR, 2, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, false, Validator.NONE),
            f("directionId", "direction_id", "研究方向", FieldType.STRING, RustType.STR, 3, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, false, Validator.NONE)
                )));
        /** 登记模型：教师可带专业（教师可带专业）。 */
        register(new ModelMeta(
                "disTeacherProfession", "教师可带专业", "dis_teacher_profession", "fa-link", "${id}",
                ModelPermission.ADMIN, ModelPermission.ADMIN, ModelPermission.ADMIN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, false, Validator.NONE),
            f("teacherId", "teacher_id", "教师", FieldType.STRING, RustType.STR, 2, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, false, Validator.NONE),
            f("professionId", "profession_id", "专业", FieldType.STRING, RustType.STR, 3, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, false, Validator.NONE)
                )));
        /** 登记模型：毕业论文成绩（毕业论文成绩）。 */
        register(new ModelMeta(
                "disScore", "毕业论文成绩", "dis_score", "fa-award", "${paperId}",
                ModelPermission.ADMIN, ModelPermission.ADMIN, ModelPermission.ADMIN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("paperId", "paper_id", "论文", FieldType.STRING, RustType.STR, 2, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(true, "", 0, 0, "", "", "")),
            f("proposalScore", "proposal_score", "开题评分", FieldType.NUMBER, RustType.DECIMAL, 3, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("midtermScore", "midterm_score", "中期评分", FieldType.NUMBER, RustType.DECIMAL, 4, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("thesisScore", "thesis_score", "论文成绩", FieldType.NUMBER, RustType.DECIMAL, 5, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("defenseScore", "defense_score", "答辩成绩", FieldType.NUMBER, RustType.DECIMAL, 6, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("comprehensiveScore", "comprehensive_score", "总评成绩", FieldType.NUMBER, RustType.DECIMAL, 7, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("grade", "grade", "等级", FieldType.STRING, RustType.STR, 8, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(false, "", 0, 16, "", "", "")),
            f("status", "status", "评定状态", FieldType.STRING, RustType.STR, 9, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(false, "", 0, 32, "", "", "")),
            f("scoredBy", "scored_by", "评定人", FieldType.STRING, RustType.STR, 10, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(false, "", 0, 255, "", "", "")),
            f("scoredAt", "scored_at", "评定时间", FieldType.DATE, RustType.DATE_TIME, 11, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("examScore", "exam_score", "考试标注成绩", FieldType.NUMBER, RustType.DECIMAL, 12, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE)
                )));
        /** 登记模型：论文过程记录（论文过程记录）。 */
        register(new ModelMeta(
                "disProgress", "论文过程记录", "dis_progress", "fa-tasks", "${stageName}",
                ModelPermission.ADMIN, ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("paperId", "paper_id", "论文", FieldType.STRING, RustType.STR, 2, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(true, "", 0, 0, "", "", "")),
            f("stepNo", "step_no", "节点序号", FieldType.NUMBER, RustType.INT, 3, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("stageCode", "stage_code", "阶段码", FieldType.STRING, RustType.STR, 4, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(true, "", 0, 64, "", "", "")),
            f("stageName", "stage_name", "阶段名称", FieldType.STRING, RustType.STR, 5, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(true, "", 0, 64, "", "", "")),
            f("status", "status", "节点状态", FieldType.STRING, RustType.STR, 6, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(false, "", 0, 32, "", "", "")),
            f("submitterId", "submitter_id", "提交人", FieldType.STRING, RustType.STR, 7, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(false, "", 0, 255, "", "", "")),
            f("submittedAt", "submitted_at", "提交时间", FieldType.DATE, RustType.DATE_TIME, 8, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("reviewedAt", "reviewed_at", "审核时间", FieldType.DATE, RustType.DATE_TIME, 9, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("reviewerId", "reviewer_id", "审核人", FieldType.STRING, RustType.STR, 10, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(false, "", 0, 255, "", "", "")),
            f("comment", "comment", "意见", FieldType.STRING, RustType.STR, 11, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(false, "", 0, 500, "", "", "")),
            f("attachmentName", "attachment_name", "材料名称", FieldType.STRING, RustType.STR, 12, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(false, "", 0, 255, "", "", "")),
            f("version", "version", "版本号", FieldType.STRING, RustType.STR, 13, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(false, "", 0, 32, "", "", ""))
                )));
        /** 登记模型：员工（员工）。 */
        register(new ModelMeta(
                "employee", "员工", "ims_employee", "fa-id-card", "${name}",
                ModelPermission.LEAST, ModelPermission.NORMAL, ModelPermission.ADMIN, "", "", "",
                List.of(
            f("id", "employee_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("empNo", "employee_no", "工号", FieldType.STRING, RustType.STR, 2, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "工号不能为空", 2, 32, "工号长度需在 2–32 之间", "", "")),
            f("name", "employee_name", "姓名", FieldType.STRING, RustType.STR, 3, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "姓名不能为空", 0, 32, "姓名最长 32 个字符", "", "")),
            f("deptId", "dept_id", "部门", FieldType.ASSOCIATION_ID, RustType.STR, 4, ModelPermission.LEAST, ModelPermission.NORMAL, "department", null, null, false, false, true, Validator.NONE),
            f("dept", "dept_id", "部门", FieldType.ASSOCIATION_MODEL, RustType.STR, 5, ModelPermission.LEAST, ModelPermission.NORMAL, "department", null, null, false, false, true, Validator.NONE),
            f("position", "position", "岗位", FieldType.STRING, RustType.STR, 6, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("phone", "phone", "手机号", FieldType.STRING, RustType.STR, 7, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("email", "email", "邮箱", FieldType.STRING, RustType.STR, 8, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("hireDate", "hire_date", "入职日期", FieldType.DATE, RustType.DATE, 9, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("status", "employee_status", "状态", FieldType.ENUM, RustType.ENUM, 10, ModelPermission.LEAST, ModelPermission.NORMAL, null, "RecordStatus", null, false, false, true, Validator.NONE),
            f("createBy", "create_by", "创建人", FieldType.NUMBER, RustType.STR, 20, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, false, Validator.NONE),
            f("createdAt", "created_at", "创建时间", FieldType.DATE, RustType.DATE_TIME, 21, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, false, Validator.NONE)
                )));
        /** 登记模型：考试试卷（考试试卷）。 */
        register(new ModelMeta(
                "disExamPaper", "考试试卷", "dis_exam_paper", "fa-file-circle-question", "${title}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("title", "title", "试卷名称", FieldType.STRING, RustType.STR, 2, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "试卷名称不能为空", 0, 255, "", "", "")),
            f("description", "description", "试卷说明", FieldType.STRING, RustType.STR, 3, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(false, "", 0, 255, "", "", "")),
            f("totalScore", "total_score", "总分", FieldType.NUMBER, RustType.DECIMAL, 4, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 0, "", "", "")),
            f("passScore", "pass_score", "及格线", FieldType.NUMBER, RustType.DECIMAL, 5, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 0, "", "", "")),
            f("enabled", "enabled", "是否开放", FieldType.BOOLEAN, RustType.BOOL, 6, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 0, "", "", "")),
            f("createdAt", "created_at", "创建时间", FieldType.STRING, RustType.STR, 7, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 32, "", "", "")),
            f("ownerTeacherId", "owner_teacher_id", "出题教师", FieldType.STRING, RustType.STR, 8, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(false, "", 0, 255, "", "", "")),
            f("audience", "audience", "作答范围", FieldType.STRING, RustType.STR, 9, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 16, "", "", "")),
            f("showAnswerAfterSubmit", "show_answer_after_submit", "交卷后展示答案", FieldType.BOOLEAN, RustType.BOOL, 10, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 0, "", "", "")),
            f("useForFinalScore", "use_for_final_score", "用于最终评分标注", FieldType.BOOLEAN, RustType.BOOL, 11, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 0, "", "", "")),
            f("examMode", "exam_mode", "试卷用途", FieldType.STRING, RustType.STR, 12, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 16, "", "", "")),
            f("targetStudentId", "target_student_id", "指定学生", FieldType.STRING, RustType.STR, 13, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(false, "", 0, 255, "", "", "")),
            f("timeLimitMinutes", "time_limit_minutes", "限时分钟", FieldType.NUMBER, RustType.INT, 14, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 600, "", "", "")),
            f("startAt", "start_at", "开始时间", FieldType.STRING, RustType.STR, 15, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(false, "", 0, 32, "", "", "")),
            f("endAt", "end_at", "截止时间", FieldType.STRING, RustType.STR, 16, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(false, "", 0, 32, "", "", "")),
            f("scoreRatio", "score_ratio", "占分数比例", FieldType.NUMBER, RustType.DECIMAL, 17, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 100, "", "", "")),
            f("retakeOfPaperId", "retake_of_paper_id", "补考原试卷", FieldType.STRING, RustType.STR, 18, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(false, "", 0, 255, "", "", "")),
            f("retakeRatio", "retake_ratio", "补考折算比例", FieldType.NUMBER, RustType.DECIMAL, 19, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 1, "", "", ""))
                )));
        /** 登记模型：考试试题（考试试题）。 */
        register(new ModelMeta(
                "disExamQuestion", "考试试题", "dis_exam_question", "fa-circle-question", "${title}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("paperId", "paper_id", "所属试卷", FieldType.STRING, RustType.STR, 2, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("title", "title", "题干", FieldType.STRING, RustType.STR, 3, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "题干不能为空", 0, 255, "", "", "")),
            f("kind", "kind", "题型", FieldType.STRING, RustType.STR, 4, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 16, "", "", "")),
            f("score", "score", "分值", FieldType.NUMBER, RustType.DECIMAL, 5, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 100, "", "", "")),
            f("sortNo", "sort_no", "排序号", FieldType.NUMBER, RustType.INT, 6, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 100000, "", "", "")),
            f("enabled", "enabled", "是否启用", FieldType.BOOLEAN, RustType.BOOL, 7, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 0, "", "", "")),
            f("standardAnswer", "standard_answer", "参考答案", FieldType.STRING, RustType.STR, 8, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(false, "", 0, 255, "", "", ""))
                )));
        /** 登记模型：考试选项（考试选项）。 */
        register(new ModelMeta(
                "disExamOption", "考试选项", "dis_exam_option", "fa-circle-dot", "${label}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("questionId", "question_id", "所属试题", FieldType.STRING, RustType.STR, 2, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("label", "label", "选项内容", FieldType.STRING, RustType.STR, 3, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "选项内容不能为空", 0, 255, "", "", "")),
            f("isCorrect", "is_correct", "正确答案", FieldType.BOOLEAN, RustType.BOOL, 4, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 0, "", "", "")),
            f("sortNo", "sort_no", "排序号", FieldType.NUMBER, RustType.INT, 5, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 100000, "", "", ""))
                )));
        /** 登记模型：考试作答记录（考试作答记录）。 */
        register(new ModelMeta(
                "disExamAttempt", "考试作答记录", "dis_exam_attempt", "fa-clipboard-list", "${id}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("paperId", "paper_id", "试卷编号", FieldType.STRING, RustType.STR, 2, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("studentId", "student_id", "学生编号", FieldType.STRING, RustType.STR, 3, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("objectiveScore", "objective_score", "客观题得分", FieldType.NUMBER, RustType.DECIMAL, 4, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 0, "", "", "")),
            f("totalScore", "total_score", "总得分", FieldType.NUMBER, RustType.DECIMAL, 5, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 0, "", "", "")),
            f("submittedAt", "submitted_at", "提交时间", FieldType.STRING, RustType.STR, 6, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 32, "", "", "")),
            f("defenseResult", "defense_result", "答辩判定", FieldType.STRING, RustType.STR, 7, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(false, "", 0, 16, "", "", "")),
            f("defenseRemark", "defense_remark", "答辩评语", FieldType.STRING, RustType.STR, 8, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(false, "", 0, 255, "", "", ""))
                )));
        /** 登记模型：考试作答明细（考试作答明细）。 */
        register(new ModelMeta(
                "disExamAnswer", "考试作答明细", "dis_exam_answer", "fa-list-check", "${id}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("attemptId", "attempt_id", "作答记录", FieldType.STRING, RustType.STR, 2, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("questionId", "question_id", "试题编号", FieldType.STRING, RustType.STR, 3, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("selectedOptions", "selected_options", "所选选项", FieldType.STRING, RustType.STR, 4, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 1000, "", "", "")),
            f("textAnswer", "text_answer", "主观题答案", FieldType.STRING, RustType.STR, 5, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("score", "score", "得分", FieldType.NUMBER, RustType.DECIMAL, 6, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 0, "", "", "")),
            f("correct", "correct", "是否正确", FieldType.BOOLEAN, RustType.BOOL, 7, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 0, "", "", ""))
                )));
        /** 登记模型：试卷分享（试卷分享）。 */
        register(new ModelMeta(
                "disExamShare", "试卷分享", "dis_exam_share", "fa-share-nodes", "${paperId}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("paperId", "paper_id", "试卷编号", FieldType.STRING, RustType.STR, 2, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("ownerTeacherId", "owner_teacher_id", "出题教师", FieldType.STRING, RustType.STR, 3, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("teacherId", "teacher_id", "接收教师", FieldType.STRING, RustType.STR, 4, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("canEdit", "can_edit", "允许编辑", FieldType.BOOLEAN, RustType.BOOL, 5, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 0, "", "", "")),
            f("createdAt", "created_at", "分享时间", FieldType.STRING, RustType.STR, 6, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 32, "", "", ""))
                )));
        /** 登记模型：答题会话（答题会话）。 */
        register(new ModelMeta(
                "disExamSession", "答题会话", "dis_exam_session", "fa-hourglass-half", "${paperId}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("paperId", "paper_id", "试卷编号", FieldType.STRING, RustType.STR, 2, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("studentId", "student_id", "学生编号", FieldType.STRING, RustType.STR, 3, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("startedAt", "started_at", "开始时间", FieldType.STRING, RustType.STR, 4, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 32, "", "", ""))
                )));
        /** 登记模型：考试直评分（考试直评分）。 */
        register(new ModelMeta(
                "disExamDirectScore", "考试直评分", "dis_exam_direct_score", "fa-star-half-stroke", "${paperId}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("paperId", "paper_id", "试卷编号", FieldType.STRING, RustType.STR, 2, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("studentId", "student_id", "学生编号", FieldType.STRING, RustType.STR, 3, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("teacherId", "teacher_id", "评分教师", FieldType.STRING, RustType.STR, 4, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("scoreMode", "score_mode", "评价方式", FieldType.STRING, RustType.STR, 5, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 16, "", "", "")),
            f("score", "score", "成绩", FieldType.NUMBER, RustType.DECIMAL, 6, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 0, "", "", "")),
            f("remark", "remark", "评价说明", FieldType.STRING, RustType.STR, 7, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(false, "", 0, 255, "", "", "")),
            f("createdAt", "created_at", "评价时间", FieldType.STRING, RustType.STR, 8, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 32, "", "", ""))
                )));
        /** 登记模型：收费项目（收费项目）。 */
        register(new ModelMeta(
                "payProduct", "收费项目", "pay_product", "fa-credit-card", "${name}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "product_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("code", "product_code", "收费编码", FieldType.STRING, RustType.STR, 2, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "收费编码不能为空", 0, 64, "收费编码最长 64 个字符", "", "")),
            f("name", "product_name", "收费项目", FieldType.STRING, RustType.STR, 3, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "收费项目名称不能为空", 0, 128, "收费项目名称最长 128 个字符", "", "")),
            f("amountCents", "amount_cents", "金额（分）", FieldType.NUMBER, RustType.LONG, 4, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 100000000, "金额超出允许范围", "", "")),
            f("freeQuota", "free_quota", "免费额度", FieldType.NUMBER, RustType.INT, 5, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 100000, "", "", "")),
            f("bizType", "biz_type", "业务类型", FieldType.STRING, RustType.STR, 6, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "业务类型不能为空", 0, 64, "", "", "")),
            f("enabled", "enabled", "是否启用", FieldType.BOOLEAN, RustType.BOOL, 7, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 0, "", "", "")),
            f("sortNo", "sort_no", "排序号", FieldType.NUMBER, RustType.INT, 8, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 100000, "", "", ""))
                )));
        /** 登记模型：支付订单（支付订单）。 */
        register(new ModelMeta(
                "payOrder", "支付订单", "pay_order", "fa-file-invoice-dollar", "${orderNo}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "order_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("orderNo", "order_no", "订单号", FieldType.STRING, RustType.STR, 2, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "订单号不能为空", 0, 64, "", "", "")),
            f("portal", "portal_code", "入口编号", FieldType.STRING, RustType.STR, 3, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 32, "", "", "")),
            f("userId", "user_id", "用户编号", FieldType.STRING, RustType.STR, 4, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("profileId", "profile_id", "档案编号", FieldType.STRING, RustType.STR, 5, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("productId", "product_id", "收费项目编号", FieldType.STRING, RustType.STR, 6, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("bizRefId", "biz_ref_id", "业务关联编号", FieldType.STRING, RustType.STR, 7, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("amountCents", "amount_cents", "应付金额（分）", FieldType.NUMBER, RustType.LONG, 8, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 100000000, "", "", "")),
            f("currency", "currency", "币种", FieldType.STRING, RustType.STR, 9, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 8, "", "", "")),
            f("status", "order_status", "订单状态", FieldType.STRING, RustType.STR, 10, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 32, "", "", "")),
            f("channel", "pay_channel", "支付通道", FieldType.STRING, RustType.STR, 11, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 32, "", "", "")),
            f("expireAt", "expire_at", "过期时间", FieldType.DATE, RustType.DATE_TIME, 12, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("paidAt", "paid_at", "支付时间", FieldType.DATE, RustType.DATE_TIME, 13, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE)
                )));
        /** 登记模型：支付流水（支付流水）。 */
        register(new ModelMeta(
                "payTransaction", "支付流水", "pay_transaction", "fa-exchange-alt", "${tradeNo}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "transaction_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("orderId", "order_id", "订单编号", FieldType.STRING, RustType.STR, 2, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("channel", "channel_code", "通道", FieldType.STRING, RustType.STR, 3, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 32, "", "", "")),
            f("tradeNo", "trade_no", "交易号", FieldType.STRING, RustType.STR, 4, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 128, "", "", "")),
            f("amountCents", "amount_cents", "金额（分）", FieldType.NUMBER, RustType.LONG, 5, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 100000000, "", "", "")),
            f("status", "tx_status", "流水状态", FieldType.STRING, RustType.STR, 6, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 32, "", "", "")),
            f("idempotencyKey", "idempotency_key", "幂等标识", FieldType.STRING, RustType.STR, 7, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("rawNote", "raw_note", "核对说明", FieldType.STRING, RustType.STR, 8, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(false, "", 0, 255, "", "", "")),
            f("createdAt", "created_at", "创建时间", FieldType.DATE, RustType.DATE_TIME, 9, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE)
                )));
        /** 登记模型：退款记录（退款记录）。 */
        register(new ModelMeta(
                "payRefund", "退款记录", "pay_refund", "fa-undo", "${reason}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "refund_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("orderId", "order_id", "订单编号", FieldType.STRING, RustType.STR, 2, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("amountCents", "amount_cents", "退款金额（分）", FieldType.NUMBER, RustType.LONG, 3, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 100000000, "", "", "")),
            f("reason", "reason", "退款原因", FieldType.STRING, RustType.STR, 4, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("status", "refund_status", "退款状态", FieldType.STRING, RustType.STR, 5, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 32, "", "", "")),
            f("createdAt", "created_at", "创建时间", FieldType.DATE, RustType.DATE_TIME, 6, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE)
                )));
        /** 登记模型：权限点（权限点）。 */
        register(new ModelMeta(
                "permission", "权限点", "sys_permission", "fa-key", "${name}",
                ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, ModelPermission.SUPER_ADMIN, "", "", "",
                List.of(
            f("id", "perm_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("code", "perm_code", "编码", FieldType.STRING, RustType.STR, 2, ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, null, null, null, false, false, true, v(true, "权限编码不能为空", 0, 0, "", "", "")),
            f("name", "perm_name", "名称", FieldType.STRING, RustType.STR, 3, ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, null, null, null, false, false, true, v(true, "权限名称不能为空", 0, 0, "", "", "")),
            f("groupName", "group_name", "分组", FieldType.STRING, RustType.STR, 4, ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("sortNo", "sort_no", "排序", FieldType.NUMBER, RustType.INT, 5, ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("remark", "remark", "备注", FieldType.STRING, RustType.STR, 6, ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, null, null, null, false, false, true, Validator.NONE)
                )));
        /** 登记模型：用户侧入口（用户侧入口）。 */
        register(new ModelMeta(
                "sysPortal", "用户侧入口", "sys_portal", "fa-door-open", "${name}",
                ModelPermission.LEAST, ModelPermission.NORMAL, ModelPermission.ADMIN, "", "", "",
                List.of(
            f("id", "id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("code", "code", "入口编号", FieldType.STRING, RustType.STR, 2, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "入口编号不能为空", 0, 32, "入口编号最长 32 个字符", "", "")),
            f("name", "name", "入口名称", FieldType.STRING, RustType.STR, 3, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "入口名称不能为空", 0, 64, "入口名称最长 64 个字符", "", "")),
            f("description", "description", "入口说明", FieldType.STRING, RustType.STR, 4, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("enabled", "enabled", "是否启用", FieldType.BOOLEAN, RustType.BOOL, 5, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("sortNo", "sort_no", "排序号", FieldType.NUMBER, RustType.INT, 6, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE)
                )));
        /** 登记模型：用户侧账号（用户侧账号）。 */
        register(new ModelMeta(
                "sysPortalUser", "用户侧账号", "sys_portal_user", "fa-user-graduate", "${account}",
                ModelPermission.LEAST, ModelPermission.NORMAL, ModelPermission.ADMIN, "", "", "",
                List.of(
            f("id", "id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("portalId", "portal_id", "所属入口", FieldType.STRING, RustType.STR, 2, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "所属入口不能为空", 0, 0, "", "", "")),
            f("account", "account", "登录账号", FieldType.STRING, RustType.STR, 3, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "登录账号不能为空", 0, 64, "登录账号最长 64 个字符", "[A-Za-z0-9_.-]{3,64}", "登录账号需为 3–64 位字母、数字或下划线")),
            f("passwordHash", "password_hash", "登录密码", FieldType.STRING, RustType.STR, 4, ModelPermission.LEAST, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("name", "name", "姓名", FieldType.STRING, RustType.STR, 5, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(true, "姓名不能为空", 0, 32, "姓名最长 32 个字符", "", "")),
            f("gender", "gender", "性别", FieldType.STRING, RustType.STR, 6, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 16, "", "", "")),
            f("cohort", "cohort", "届别", FieldType.NUMBER, RustType.INT, 7, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("status", "status", "账号状态", FieldType.STRING, RustType.STR, 8, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 32, "", "", "")),
            f("email", "email", "邮箱", FieldType.STRING, RustType.STR, 9, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, v(false, "", 0, 128, "", "", "")),
            f("emailVerified", "email_verified", "邮箱已验证", FieldType.BOOLEAN, RustType.BOOL, 10, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, true, Validator.NONE),
            f("profileId", "profile_id", "档案编号", FieldType.STRING, RustType.STR, 11, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, false, Validator.NONE),
            f("departmentId", "department_id", "院系编号", FieldType.STRING, RustType.STR, 12, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, false, Validator.NONE),
            f("tokenVersion", "token_version", "失效标记", FieldType.NUMBER, RustType.LONG, 13, ModelPermission.LEAST, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("createdAt", "created_at", "创建时间", FieldType.DATE, RustType.DATE_TIME, 14, ModelPermission.LEAST, ModelPermission.NORMAL, null, null, null, false, false, false, Validator.NONE)
                )));
        /** 登记模型：业务附件（业务附件）。 */
        register(new ModelMeta(
                "recordAttachment", "业务附件", "ims_record_attachment", "fa-user-friends", "${name}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "attachment_id", "id", FieldType.MODEL_ID, RustType.STR, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("fileId", "file_id", "fileId", FieldType.STRING, RustType.STR, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("ticketId", "ticket_id", "ticketId", FieldType.STRING, RustType.STR, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("assetId", "asset_id", "assetId", FieldType.STRING, RustType.STR, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("name", "file_name", "name", FieldType.STRING, RustType.STR, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("contentType", "content_type", "contentType", FieldType.STRING, RustType.STR, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("size", "byte_size", "size", FieldType.NUMBER, RustType.LONG, 0, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE)
                )));
        /** 登记模型：角色（角色）。 */
        register(new ModelMeta(
                "role", "角色", "sys_role", "fa-user-shield", "${name}",
                ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, ModelPermission.SUPER_ADMIN, "", "", "",
                List.of(
            f("id", "role_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("code", "role_code", "编码", FieldType.STRING, RustType.STR, 2, ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, null, null, null, false, false, true, v(true, "角色编码不能为空", 0, 32, "角色编码最长 32 个字符", "", "")),
            f("name", "role_name", "名称", FieldType.STRING, RustType.STR, 3, ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, null, null, null, false, false, true, v(true, "角色名称不能为空", 0, 0, "", "", "")),
            f("level", "role_level", "等级", FieldType.NUMBER, RustType.INT, 4, ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("dataScope", "data_scope", "数据范围", FieldType.ENUM, RustType.ENUM, 5, ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, null, "DataScope", null, false, false, true, Validator.NONE),
            f("builtin", "builtin", "内置", FieldType.BOOLEAN, RustType.BOOL, 6, ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("remark", "remark", "备注", FieldType.STRING, RustType.STR, 7, ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, null, null, null, false, false, true, Validator.NONE)
                )));
        /** 登记模型：角色权限（角色权限）。 */
        register(new ModelMeta(
                "rolePermission", "角色权限", "sys_role_permission", "fa-link", "${id}",
                ModelPermission.ADMIN, ModelPermission.ADMIN, ModelPermission.ADMIN, "", "", "",
                List.of(
            f("id", "role_perm_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("roleId", "role_id", "角色", FieldType.ASSOCIATION_ID, RustType.STR, 2, ModelPermission.ADMIN, ModelPermission.ADMIN, "role", null, null, false, false, true, Validator.NONE),
            f("role", "role_id", "角色", FieldType.ASSOCIATION_MODEL, RustType.STR, 3, ModelPermission.ADMIN, ModelPermission.ADMIN, "role", null, null, false, false, true, Validator.NONE),
            f("permissionId", "perm_id", "权限", FieldType.ASSOCIATION_ID, RustType.STR, 4, ModelPermission.ADMIN, ModelPermission.ADMIN, "permission", null, null, false, false, true, Validator.NONE),
            f("permission", "perm_id", "权限", FieldType.ASSOCIATION_MODEL, RustType.STR, 5, ModelPermission.ADMIN, ModelPermission.ADMIN, "permission", null, null, false, false, true, Validator.NONE)
                )));
        /** 登记模型：问卷题目（问卷题目）。 */
        register(new ModelMeta(
                "disSurveyQuestion", "问卷题目", "dis_survey_question", "fa-list-check", "${title}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("title", "title", "题目标题", FieldType.STRING, RustType.STR, 2, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "题目标题不能为空", 0, 255, "题目标题最长 255 个字符", "", "")),
            f("kind", "kind", "题型", FieldType.STRING, RustType.STR, 3, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "题型不能为空", 0, 16, "", "", "")),
            f("required", "required", "是否必答", FieldType.BOOLEAN, RustType.BOOL, 4, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 0, "", "", "")),
            f("sortNo", "sort_no", "排序号", FieldType.NUMBER, RustType.INT, 5, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 100000, "", "", "")),
            f("enabled", "enabled", "是否启用", FieldType.BOOLEAN, RustType.BOOL, 6, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 0, "", "", "")),
            f("createdAt", "created_at", "创建时间", FieldType.STRING, RustType.STR, 7, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 32, "", "", "")),
            f("minLength", "min_length", "最少字数", FieldType.NUMBER, RustType.INT, 8, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(false, "", 0, 255, "", "", "")),
            f("maxLength", "max_length", "最多字数", FieldType.NUMBER, RustType.INT, 9, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(false, "", 0, 255, "", "", ""))
                )));
        /** 登记模型：问卷选项（问卷选项）。 */
        register(new ModelMeta(
                "disSurveyOption", "问卷选项", "dis_survey_option", "fa-circle-dot", "${label}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("questionId", "question_id", "所属题目", FieldType.STRING, RustType.STR, 2, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("label", "label", "选项内容", FieldType.STRING, RustType.STR, 3, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "选项内容不能为空", 0, 255, "", "", "")),
            f("score", "score", "分值", FieldType.NUMBER, RustType.DECIMAL, 4, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 10, "", "", "")),
            f("sortNo", "sort_no", "排序号", FieldType.NUMBER, RustType.INT, 5, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 100000, "", "", ""))
                )));
        /** 登记模型：问卷答卷（问卷答卷）。 */
        register(new ModelMeta(
                "disSurveySubmission", "问卷答卷", "dis_survey_submission", "fa-clipboard-check", "${id}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("studentId", "student_id", "学生编号", FieldType.STRING, RustType.STR, 2, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("teacherId", "teacher_id", "指导老师编号", FieldType.STRING, RustType.STR, 3, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("avgScore", "avg_score", "平均分", FieldType.NUMBER, RustType.DECIMAL, 4, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 0, "", "", "")),
            f("submittedAt", "submitted_at", "提交时间", FieldType.STRING, RustType.STR, 5, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 32, "", "", ""))
                )));
        /** 登记模型：问卷作答明细（问卷作答明细）。 */
        register(new ModelMeta(
                "disSurveyItem", "问卷作答明细", "dis_survey_item", "fa-list-ol", "${id}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("submissionId", "submission_id", "答卷编号", FieldType.STRING, RustType.STR, 2, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("questionId", "question_id", "题目编号", FieldType.STRING, RustType.STR, 3, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("selectedOptions", "selected_options", "所选选项", FieldType.STRING, RustType.STR, 4, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("textAnswer", "text_answer", "主观题答案", FieldType.STRING, RustType.STR, 5, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 255, "", "", "")),
            f("score", "score", "本题得分", FieldType.NUMBER, RustType.DECIMAL, 6, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, v(true, "", 0, 0, "", "", ""))
                )));
        /** 登记模型：文件（文件）。 */
        register(new ModelMeta(
                "sysFile", "文件", "sys_file", "fa-file-image-o", "${name}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "file_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("name", "file_name", "文件名", FieldType.STRING, RustType.STR, 2, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, v(true, "文件名不能为空", 0, 200, "文件名最长 200 个字符", "", "")),
            f("contentType", "content_type", "类型", FieldType.STRING, RustType.STR, 3, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("size", "file_size", "大小", FieldType.NUMBER, RustType.LONG, 4, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("data", "file_data", "内容", FieldType.IMAGE, RustType.BYTES, 5, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("createBy", "create_by", "上传者", FieldType.STRING, RustType.STR, 6, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("createdAt", "created_at", "上传时间", FieldType.DATE, RustType.DATE_TIME, 7, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("chatPrivate", "chat_private", "对话私有", FieldType.BOOLEAN, RustType.BOOL, 8, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE)
                )));
        /** 登记模型：系统设置（系统设置）。 */
        register(new ModelMeta(
                "sysSetting", "系统设置", "sys_setting", "fa-picture-o", "${settingKey}",
                ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
                List.of(
            f("id", "setting_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("settingKey", "setting_key", "键", FieldType.STRING, RustType.STR, 2, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, v(true, "设置键不能为空", 0, 64, "设置键最长 64 个字符", "", "")),
            f("settingValue", "setting_value", "值", FieldType.IMAGE, RustType.STR, 3, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, true, Validator.NONE),
            f("updatedAt", "updated_at", "更新时间", FieldType.DATE, RustType.DATE_TIME, 4, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE)
                )));
        /** 登记模型：工单（工单）。 */
        register(new ModelMeta(
                "ticket", "工单", "ims_ticket", "fa-life-ring", "${title}",
                ModelPermission.LEAST, ModelPermission.LEAST, ModelPermission.ADMIN, "", "", "",
                List.of(
            f("id", "ticket_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.LEAST, ModelPermission.LEAST, null, null, null, false, false, true, Validator.NONE),
            f("title", "title", "标题", FieldType.STRING, RustType.STR, 2, ModelPermission.LEAST, ModelPermission.LEAST, null, null, null, false, false, true, v(true, "标题不能为空", 0, 120, "标题最长 120 个字符", "", "")),
            f("priority", "priority", "优先级", FieldType.ENUM, RustType.ENUM, 4, ModelPermission.LEAST, ModelPermission.LEAST, null, "TicketPriority", null, false, false, true, Validator.NONE),
            f("status", "ticket_status", "状态", FieldType.ENUM, RustType.ENUM, 5, ModelPermission.LEAST, ModelPermission.LEAST, null, "TicketStatus", null, false, false, true, Validator.NONE),
            f("deptId", "dept_id", "所属部门", FieldType.ASSOCIATION_ID, RustType.STR, 6, ModelPermission.LEAST, ModelPermission.LEAST, "department", null, null, false, false, true, Validator.NONE),
            f("dept", "dept_id", "所属部门", FieldType.ASSOCIATION_MODEL, RustType.STR, 7, ModelPermission.LEAST, ModelPermission.LEAST, "department", null, null, false, false, true, Validator.NONE),
            f("assigneeId", "assignee_id", "处理人", FieldType.ASSOCIATION_ID, RustType.STR, 8, ModelPermission.LEAST, ModelPermission.LEAST, "user", null, null, false, false, true, Validator.NONE),
            f("assignee", "assignee_id", "处理人", FieldType.ASSOCIATION_MODEL, RustType.STR, 9, ModelPermission.LEAST, ModelPermission.LEAST, "user", null, null, false, false, true, Validator.NONE),
            f("description", "description", "描述", FieldType.STRING, RustType.STR, 10, ModelPermission.LEAST, ModelPermission.LEAST, null, null, null, false, false, true, Validator.NONE),
            f("dueDate", "due_date", "截止日期", FieldType.DATE, RustType.DATE, 11, ModelPermission.LEAST, ModelPermission.LEAST, null, null, null, false, false, true, Validator.NONE),
            f("createBy", "create_by", "创建人", FieldType.NUMBER, RustType.STR, 20, ModelPermission.LEAST, ModelPermission.LEAST, null, null, null, false, false, false, Validator.NONE),
            f("createdAt", "created_at", "创建时间", FieldType.DATE, RustType.DATE_TIME, 21, ModelPermission.LEAST, ModelPermission.LEAST, null, null, null, false, false, false, Validator.NONE),
            f("updatedAt", "updated_at", "更新时间", FieldType.DATE, RustType.DATE_TIME, 22, ModelPermission.LEAST, ModelPermission.LEAST, null, null, null, false, false, false, Validator.NONE)
                )));
        /** 登记模型：用户（用户）。 */
        register(new ModelMeta(
                "user", "用户", "sys_user", "fa-users", "${name}",
                ModelPermission.ADMIN, ModelPermission.ADMIN, ModelPermission.SUPER_ADMIN, "", "", "",
                List.of(
            f("id", "user_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("username", "user_name", "账号", FieldType.STRING, RustType.STR, 2, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(true, "账号不能为空", 0, 0, "", "[A-Za-z0-9_]{3,32}", "账号必须是 3–32 位字母、数字或下划线")),
            f("passwordHash", "password_hash", "密码", FieldType.STRING, RustType.STR, 3, ModelPermission.ADMIN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("name", "display_name", "姓名", FieldType.STRING, RustType.STR, 4, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, v(true, "姓名不能为空", 0, 32, "姓名最长 32 个字符", "", "")),
            f("deptId", "dept_id", "部门", FieldType.ASSOCIATION_ID, RustType.STR, 5, ModelPermission.ADMIN, ModelPermission.ADMIN, "department", null, null, false, false, true, Validator.NONE),
            f("dept", "dept_id", "部门", FieldType.ASSOCIATION_MODEL, RustType.STR, 6, ModelPermission.ADMIN, ModelPermission.ADMIN, "department", null, null, false, false, true, Validator.NONE),
            f("phone", "phone", "手机号", FieldType.STRING, RustType.STR, 7, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("email", "email", "邮箱", FieldType.STRING, RustType.STR, 8, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("status", "user_status", "状态", FieldType.ENUM, RustType.ENUM, 9, ModelPermission.ADMIN, ModelPermission.ADMIN, null, "RecordStatus", null, false, false, true, Validator.NONE),
            f("tokenVersion", "token_version", "令牌版本", FieldType.NUMBER, RustType.INT, 10, ModelPermission.ADMIN, ModelPermission.FORBIDDEN, null, null, null, false, false, false, Validator.NONE),
            f("createdAt", "created_at", "创建时间", FieldType.DATE, RustType.DATE_TIME, 11, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, false, Validator.NONE),
            f("avatar", "avatar", "头像", FieldType.IMAGE, RustType.STR, 12, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE)
                )));
        /** 登记模型：用户角色（用户角色）。 */
        register(new ModelMeta(
                "userRole", "用户角色", "sys_user_role", "fa-link", "${id}",
                ModelPermission.ADMIN, ModelPermission.ADMIN, ModelPermission.ADMIN, "", "", "",
                List.of(
            f("id", "user_role_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.ADMIN, ModelPermission.ADMIN, null, null, null, false, false, true, Validator.NONE),
            f("userId", "user_id", "用户", FieldType.ASSOCIATION_ID, RustType.STR, 2, ModelPermission.ADMIN, ModelPermission.ADMIN, "user", null, null, false, false, true, Validator.NONE),
            f("user", "user_id", "用户", FieldType.ASSOCIATION_MODEL, RustType.STR, 3, ModelPermission.ADMIN, ModelPermission.ADMIN, "user", null, null, false, false, true, Validator.NONE),
            f("roleId", "role_id", "角色", FieldType.ASSOCIATION_ID, RustType.STR, 4, ModelPermission.ADMIN, ModelPermission.ADMIN, "role", null, null, false, false, true, Validator.NONE),
            f("role", "role_id", "角色", FieldType.ASSOCIATION_MODEL, RustType.STR, 5, ModelPermission.ADMIN, ModelPermission.ADMIN, "role", null, null, false, false, true, Validator.NONE)
                )));
        /** 登记模型：界面配置（界面配置）。 */
        register(new ModelMeta(
                "viewConfig", "界面配置", "sys_view_config", "fa-sliders-h", "${modelKey}",
                ModelPermission.STUDENT, ModelPermission.STUDENT, ModelPermission.STUDENT, "", "", "",
                List.of(
            f("id", "view_id", "ID", FieldType.MODEL_ID, RustType.STR, 1, ModelPermission.STUDENT, ModelPermission.STUDENT, null, null, null, false, false, true, Validator.NONE),
            f("ownerId", "owner_id", "用户", FieldType.STRING, RustType.STR, 2, ModelPermission.STUDENT, ModelPermission.STUDENT, null, null, null, false, false, true, Validator.NONE),
            f("modelKey", "model_key", "模型", FieldType.STRING, RustType.STR, 3, ModelPermission.STUDENT, ModelPermission.STUDENT, null, null, null, false, false, true, Validator.NONE),
            f("config", "config", "配置", FieldType.STRING, RustType.STR, 4, ModelPermission.STUDENT, ModelPermission.STUDENT, null, null, null, false, false, true, Validator.NONE),
            f("updatedAt", "updated_at", "更新时间", FieldType.DATE, RustType.DATE_TIME, 5, ModelPermission.STUDENT, ModelPermission.STUDENT, null, null, null, false, false, true, Validator.NONE)
                )));
    }

    /** 登记单个模型元数据；重复 key 时后者覆盖前者。 */
    private static void register(ModelMeta meta) {
        BY_KEY.put(meta.key, meta);
    }

    /** 按模型 key 查找元数据，未知时返回 null。 */
    public static ModelMeta byKey(String key) {
        return key == null ? null : BY_KEY.get(key);
    }

    /** 返回全部模型元数据，按声明顺序。 */
    public static List<ModelMeta> all() {
        return new ArrayList<>(BY_KEY.values());
    }
}
