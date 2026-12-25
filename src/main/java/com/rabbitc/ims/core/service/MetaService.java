package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.FieldType;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.ModelPermission;
import com.rabbitc.ims.db.query.ModelRegistry;
import com.rabbitc.ims.db.query.Query;
import com.rabbitc.ims.security.PermissionSnapshot;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/**
 * 元数据下发服务：把编译期模型元数据按当前用户权限投影为前端菜单与字段 schema。
 *
 * <p>字段级权限在服务端收敛，未通过查看等级的字段不会出现在 schema 中；
 * 关联字段的选项按目标模型显示模板实时查询，不返回任意表名或列名给前端。
 */
@Service
public class MetaService {

    /** 模型注册表。 */
    private final ModelRegistry registry;
    /** 数据库执行器。 */
    private final DbExecutor db;

    /**
     * 构造元数据服务。
     *
     * @param registry 模型注册表
     * @param db 数据库执行器
     */
    public MetaService(ModelRegistry registry, DbExecutor db) {
        this.registry = registry;
        this.db = db;
    }

    /** 返回当前用户可见的侧边菜单项，按注册表顺序。 */
    public List<Map<String, Object>> nav(PermissionSnapshot user) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (String key : registry.exposedKeys()) {
            ModelMeta meta = registry.require(key);
            if (!canView(user, meta, key)) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("key", key);
            item.put("name", meta.name);
            item.put("icon", meta.icon);
            item.put("group", ModelRegistry.groupOf(meta));
            items.add(item);
        }
        return items;
    }

    /**
     * 生成单模型完整 schema，字段级权限在服务端收敛。
     *
     * @param user 当前用户权限快照
     * @param key 模型 key
     * @return 前端 schema
     */
    public Map<String, Object> schema(PermissionSnapshot user, String key) {
        ModelMeta meta = registry.require(key);
        boolean view = canView(user, meta, key);
        boolean edit = canEdit(user, meta, key);
        boolean del = canDelete(user, meta, key);
        if (!view && !edit) {
            throw ApiError.forbidden("没有查看「" + meta.name + "」的权限");
        }
        // ---- 收集关联模型列，隐藏冗余外键列 ----
        Set<String> associationColumns = meta.fields.stream()
                .filter(f -> f.ty == FieldType.ASSOCIATION_MODEL)
                .map(f -> f.column).collect(Collectors.toSet());
        // ---- 逐字段生成描述并按可见性与等级过滤 ----
        List<Map<String, Object>> fields = new ArrayList<>();
        for (FieldDef field : meta.fields) {
            if (!canReadField(user, field)) {
                continue;
            }
            fields.add(describe(user, meta, field, associationColumns));
        }
        if ("user".equals(key)) {
            Map<String, Object> password = virtualField("password", "密码", "PASSWORD", 12);
            password.put("requiredOnCreate", true);
            fields.add(password);
            Map<String, Object> roleIds = virtualField("roleIds", "角色", "MULTI_SELECT", 13);
            roleIds.put("options", associationOptions("role"));
            fields.add(roleIds);
        }
        fields.sort(Comparator.comparingInt(f -> (Integer) f.getOrDefault("order", 0)));
        List<String> searchFields = meta.fields.stream()
                .filter(f -> f.ty == FieldType.STRING && canReadField(user, f))
                .map(f -> f.name).toList();
        Map<String, Object> permissions = new LinkedHashMap<>();
        permissions.put("view", view);
        permissions.put("create", edit);
        permissions.put("edit", edit);
        permissions.put("delete", del);
        Map<String, Object> defaultSort = new LinkedHashMap<>();
        defaultSort.put("field", meta.idField().name);
        defaultSort.put("direction", "desc");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("key", key);
        out.put("name", meta.name);
        out.put("table", meta.table);
        out.put("icon", meta.icon);
        out.put("group", ModelRegistry.groupOf(meta));
        out.put("supportsAttachments", "ticket".equals(key) || "asset".equals(key));
        out.put("idField", meta.idField().name);
        out.put("permissions", permissions);
        out.put("fields", fields);
        out.put("searchFields", searchFields);
        out.put("defaultSort", defaultSort);
        return out;
    }

    /** 模型查看权限：优先权限点，否则按等级或 model:&lt;key&gt;:view 判定。 */
    public boolean canView(PermissionSnapshot user, ModelMeta meta, String key) {
        if (meta.viewKey != null && !meta.viewKey.isEmpty()) {
            return user.hasPermission(meta.viewKey);
        }
        return user.levelGranted(meta.look) || user.hasPermission("model:" + key + ":view");
    }

    /** 模型编辑权限：优先权限点，否则按等级或 model:&lt;key&gt;:edit 判定。 */
    public boolean canEdit(PermissionSnapshot user, ModelMeta meta, String key) {
        if (meta.editKey != null && !meta.editKey.isEmpty()) {
            return user.hasPermission(meta.editKey);
        }
        return user.levelGranted(meta.edit) || user.hasPermission("model:" + key + ":edit");
    }

    /** 模型删除权限：优先权限点，否则按等级或 model:&lt;key&gt;:delete 判定。 */
    public boolean canDelete(PermissionSnapshot user, ModelMeta meta, String key) {
        if (meta.deleteKey != null && !meta.deleteKey.isEmpty()) {
            return user.hasPermission(meta.deleteKey);
        }
        return user.levelGranted(meta.delete) || user.hasPermission("model:" + key + ":delete");
    }

    /** 字段级权限是否可读。 */
    public boolean canReadField(PermissionSnapshot user, FieldDef field) {
        return field.visible && ModelPermission.granted(field.lookPerm, user.level());
    }

    // ---- 字段描述 ----

    /** 生成单字段的 schema 描述。 */
    private Map<String, Object> describe(PermissionSnapshot user, ModelMeta meta,
                                         FieldDef field, Set<String> associationColumns) {
        boolean editable = field.isColumn() && !field.fixed && ModelPermission.granted(field.editPerm, user.level());
        boolean inTable = true;
        boolean inForm = editable;
        switch (field.ty) {
            case MODEL_ID -> { inTable = false; inForm = false; }
            case ASSOCIATION_MODEL -> inForm = false;
            case ASSOCIATION_ID -> inTable = !associationColumns.contains(field.column);
            case AGGREGATION -> inForm = false;
            default -> {}
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", field.name);
        out.put("column", field.column);
        out.put("text", field.text);
        out.put("type", field.ty.schemaName());
        out.put("order", field.order);
        out.put("fixed", field.fixed);
        out.put("required", field.validator.notNull);
        out.put("maxLength", field.maxLength());
        out.put("pattern", field.validator.pattern == null ? "" : field.validator.pattern);
        out.put("table", inTable);
        out.put("form", inForm);
        out.put("sortable", field.isColumn() || field.ty == FieldType.AGGREGATION);
        if (field.ty == FieldType.ENUM) {
            out.put("options", field.byEnum == null ? Map.of() : field.byEnum);
        } else if (field.ty == FieldType.ASSOCIATION_ID && field.byModel != null) {
            out.put("target", field.byModel);
            out.put("options", associationOptions(field.byModel));
        }
        return out;
    }

    /** 按目标模型显示模板读取关联下拉选项。 */
    private Map<String, String> associationOptions(String targetKey) {
        ModelMeta target = registry.get(targetKey);
        if (target == null) {
            return Map.of();
        }
        Query query = Query.of(target);
        query.limit = 200L;
        Map<String, String> options = new LinkedHashMap<>();
        try {
            for (Map<String, Object> row : db.selectAll(query)) {
                String id = target.idValue(row);
                if (!id.isEmpty()) {
                    options.put(id, target.display(row));
                }
            }
        } catch (RuntimeException ex) {
            // 关联表尚未初始化时不影响 schema 下发，仅返回空选项。
            return Map.of();
        }
        return options;
    }

    /** 构造用户模型专用的虚拟表单字段。 */
    private static Map<String, Object> virtualField(String name, String text, String type, int order) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("name", name);
        out.put("column", "");
        out.put("text", text);
        out.put("type", type);
        out.put("order", order);
        out.put("fixed", false);
        out.put("required", false);
        out.put("maxLength", -1);
        out.put("pattern", "");
        out.put("table", false);
        out.put("form", true);
        out.put("sortable", false);
        return out;
    }
}
