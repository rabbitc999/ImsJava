package com.rabbitc.ims.db.dialect;

import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.FieldType;
import com.rabbitc.ims.common.meta.RustType;

/**
 * MySQL / MariaDB 方言实现，无状态。
 * 反引号标识符与 {@code ?} 占位符；冲突由表上唯一键判定，主键仍为文本主键以跨方言一致。
 */
public final class MySqlDialectImpl implements SqlDialect {

    /** 构造无状态的 MySQL 方言实现。 */
    public MySqlDialectImpl() {
    }

    /** 返回 MySQL 方言标识。 */
    @Override
    public Dialect kind() {
        return Dialect.MYSQL;
    }

    /** 反引号包裹标识符，内嵌反引号按翻倍规则转义。 */
    @Override
    public String quote(String identifier) {
        return "`" + identifier.replace("`", "``") + "`";
    }

    /** MySQL 位置参数统一为 {@code ?}，序号由参数排列顺序隐式决定。 */
    @Override
    public String placeholder(int index) {
        return "?";
    }

    /** 按 MySQL 类型映射列；主键统一为 {@code VARCHAR(255) PRIMARY KEY}。 */
    @Override
    public String columnType(RustType rust, FieldDef field) {
        if (field.ty == FieldType.MODEL_ID) {
            return "VARCHAR(255) PRIMARY KEY";
        }
        // ---- 按承载类型映射 ----
        return switch (rust) {
            case STR, ENUM -> "VARCHAR(255)";
            case INT -> "INT";
            case LONG -> "BIGINT";
            case DECIMAL -> "DECIMAL(18, 4)";
            case BOOL -> "TINYINT(1)";
            case DATE -> "DATE";
            case DATE_TIME -> "DATETIME(6)";
            case BYTES -> "LONGBLOB";
        };
    }

    /** MySQL 使用 {@code CAST(... AS CHAR)} 得到不截断的文本。 */
    @Override
    public String textCast(String expr) {
        return "CAST(" + expr + " AS CHAR)";
    }

    /** 布尔字面量使用 {@code 1} / {@code 0}，适配 {@code TINYINT(1)}。 */
    @Override
    public String boolLiteral(boolean value) {
        return value ? "1" : "0";
    }

    /** 使用 {@code LIMIT offset, count}；仅有偏移时以最大无符号整数取到末尾。 */
    @Override
    public String limitOffset(Long limit, Long offset) {
        // ---- 分页组合 ----
        if (limit == null && offset == null) {
            return "";
        }
        if (limit != null && offset == null) {
            return " LIMIT " + Math.max(0L, limit);
        }
        if (limit != null) {
            return " LIMIT " + Math.max(0L, offset) + ", " + Math.max(0L, limit);
        }
        return " LIMIT " + Math.max(0L, offset) + ", 18446744073709551615";
    }

    /** 当前时间表达式为 {@code NOW()}。 */
    @Override
    public String nowExpr() {
        return "NOW()";
    }

    /** 生成 {@code ON DUPLICATE KEY UPDATE}，冲突由表上唯一键判定，无需列出冲突列。 */
    @Override
    public String upsertSuffix(String[] conflictColumns, String[] updateColumns) {
        if (updateColumns == null || updateColumns.length == 0) {
            return "";
        }
        String assignments = java.util.Arrays.stream(updateColumns)
            .map(column -> {
                String quoted = quote(column);
                return quoted + " = VALUES(" + quoted + ")";
            })
            .collect(java.util.stream.Collectors.joining(", "));
        return "ON DUPLICATE KEY UPDATE " + assignments;
    }
}
