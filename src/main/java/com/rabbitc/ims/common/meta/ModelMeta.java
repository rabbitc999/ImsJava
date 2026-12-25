package com.rabbitc.ims.common.meta;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 模型元数据：表名、列名、权限、显示模板与字段列表的唯一真相源。
 * 与 Rust 侧 {@code #[model]} 过程宏生成的结构一一对应，业务代码不得硬编码表名与列名。
 */
public final class ModelMeta {

    /** 模型唯一键，供路由 /api/models/{key} 使用。 */
    public final String key;
    /** 模型中文名称。 */
    public final String name;
    /** 物理表名。 */
    public final String table;
    /** 菜单图标。 */
    public final String icon;
    /** 行标题模板，形如 ${name}。 */
    public final String display;
    /** 模型查看权限等级。 */
    public final int look;
    /** 模型编辑权限等级。 */
    public final int edit;
    /** 模型删除权限等级。 */
    public final int delete;
    /** 查看权限点，为空表示不单独校验。 */
    public final String viewKey;
    /** 编辑权限点，为空表示不单独校验。 */
    public final String editKey;
    /** 删除权限点，为空表示不单独校验。 */
    public final String deleteKey;
    /** 字段定义列表。 */
    public final List<FieldDef> fields;

    /** 元数据异常时使用的主键兜底描述，避免单条请求导致服务中断。 */
    private static final FieldDef FALLBACK_ID = new FieldDef(
        "id", "id", "主键", FieldType.MODEL_ID, 0, true, false,
        ModelPermission.LEAST, ModelPermission.FORBIDDEN, RustType.STR,
        null, null, null, false, Validator.NONE
    );

    /**
     * 构造模型元数据。
     *
     * @param key 模型唯一键
     * @param name 模型中文名称
     * @param table 物理表名
     * @param icon 菜单图标
     * @param display 行标题模板
     * @param look 查看权限等级
     * @param edit 编辑权限等级
     * @param delete 删除权限等级
     * @param viewKey 查看权限点
     * @param editKey 编辑权限点
     * @param deleteKey 删除权限点
     * @param fields 字段定义列表
     */
    public ModelMeta(String key, String name, String table, String icon, String display,
                     int look, int edit, int delete, String viewKey, String editKey,
                     String deleteKey, List<FieldDef> fields) {
        this.key = key;
        this.name = name;
        this.table = table;
        this.icon = icon == null ? "" : icon;
        this.display = display == null ? "" : display;
        this.look = look;
        this.edit = edit;
        this.delete = delete;
        this.viewKey = viewKey;
        this.editKey = editKey;
        this.deleteKey = deleteKey;
        this.fields = fields == null ? List.of() : List.copyOf(fields);
    }

    /** 按字段名查找，区分大小写。 */
    public FieldDef field(String name) {
        if (name == null) {
            return null;
        }
        for (FieldDef f : fields) {
            if (f.name.equals(name)) {
                return f;
            }
        }
        return null;
    }

    /** 按物理列名查找，用于 SQL 结果行映射。 */
    public FieldDef fieldByColumn(String column) {
        if (column == null) {
            return null;
        }
        for (FieldDef f : fields) {
            if (f.column.equalsIgnoreCase(column)) {
                return f;
            }
        }
        return null;
    }

    /** 按字段名或物理列名解析。 */
    public FieldDef resolve(String nameOrColumn) {
        FieldDef f = field(nameOrColumn);
        return f != null ? f : fieldByColumn(nameOrColumn);
    }

    /** 返回全部真实列字段。 */
    public List<FieldDef> columnFields() {
        List<FieldDef> result = new ArrayList<>();
        for (FieldDef f : fields) {
            if (f.isColumn()) {
                result.add(f);
            }
        }
        return result;
    }

    /** 返回聚合字段。 */
    public List<FieldDef> aggregateFields() {
        List<FieldDef> result = new ArrayList<>();
        for (FieldDef f : fields) {
            if (f.ty == FieldType.AGGREGATION) {
                result.add(f);
            }
        }
        return result;
    }

    /** 返回主键字段定义，元数据异常时返回兜底描述。 */
    public FieldDef idField() {
        for (FieldDef f : fields) {
            if (f.ty == FieldType.MODEL_ID) {
                return f;
            }
        }
        return FALLBACK_ID;
    }

    /** 返回主键物理列名，供 SQL 拼装使用。 */
    public String idColumn() {
        return idField().column;
    }

    /** 从行数据取主键文本，缺失时返回空字符串。 */
    public String idValue(Map<String, Object> row) {
        Object value = row.get(idField().name);
        if (value == null) {
            value = row.get("id");
        }
        return value == null ? "" : String.valueOf(value);
    }

    /** 按显示模板渲染行标题，模板形如 ${name}。 */
    public String display(Map<String, Object> row) {
        String template = display.isEmpty() ? "${name}" : display;
        StringBuilder out = new StringBuilder();
        int cursor = 0;
        while (cursor < template.length()) {
            int start = template.indexOf("${", cursor);
            if (start < 0) {
                out.append(template, cursor, template.length());
                break;
            }
            out.append(template, cursor, start);
            int end = template.indexOf('}', start + 2);
            if (end < 0) {
                out.append(template, start, template.length());
                return out.toString();
            }
            String fieldName = template.substring(start + 2, end);
            Object value = row.get(fieldName);
            if (value != null) {
                out.append(value);
            }
            cursor = end + 1;
        }
        String text = out.toString().trim();
        return text.isEmpty() ? idValue(row) : text;
    }

    /** 按表名前缀推导菜单分组，与 Rust 侧口径一致。 */
    public static String groupOf(String table) {
        if (table == null) {
            return "业务数据";
        }
        if (table.startsWith("ai_")) {
            return "智能助手";
        }
        if (table.startsWith("sys_")) {
            return "系统管理";
        }
        return "业务数据";
    }
}
