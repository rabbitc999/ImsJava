package com.rabbitc.ims.db.dialect;

import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.FieldType;
import com.rabbitc.ims.common.meta.RustType;

/**
 * SQLite 方言实现，无状态。
 * 双引号标识符与 {@code ?} 占位符；仅指定偏移时补 {@code LIMIT -1}，UPSERT 需 SQLite 3.24+。
 */
public final class SqliteDialectImpl implements SqlDialect {

    /** 构造无状态的 SQLite 方言实现。 */
    public SqliteDialectImpl() {
    }

    /** 返回 SQLite 方言标识。 */
    @Override
    public Dialect kind() {
        return Dialect.SQLITE;
    }

    /** 双引号包裹标识符，内嵌双引号按翻倍规则转义。 */
    @Override
    public String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    /** SQLite 位置参数统一为 {@code ?}，序号由参数排列顺序隐式决定。 */
    @Override
    public String placeholder(int index) {
        return "?";
    }

    /** 按 SQLite 亲和类型映射列；主键统一为 {@code VARCHAR(255) PRIMARY KEY}。 */
    @Override
    public String columnType(RustType rust, FieldDef field) {
        if (field.ty == FieldType.MODEL_ID) {
            return "VARCHAR(255) PRIMARY KEY";
        }
        // ---- 按承载类型映射 ----
        return switch (rust) {
            case STR, ENUM -> "TEXT";
            case INT, LONG -> "INTEGER";
            case DECIMAL -> "NUMERIC";
            case BOOL -> "INTEGER";
            case DATE, DATE_TIME -> "TEXT";
            case BYTES -> "BLOB";
        };
    }

    /** 转为 {@code TEXT}，避免长度或类型隐式转换。 */
    @Override
    public String textCast(String expr) {
        return "CAST(" + expr + " AS TEXT)";
    }

    /** 布尔字面量使用 {@code 1} / {@code 0}。 */
    @Override
    public String boolLiteral(boolean value) {
        return value ? "1" : "0";
    }

    /** 使用 {@code LIMIT ... OFFSET ...}，仅有偏移时补 {@code LIMIT -1}。 */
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
            return " LIMIT " + Math.max(0L, limit) + " OFFSET " + Math.max(0L, offset);
        }
        return " LIMIT -1 OFFSET " + Math.max(0L, offset);
    }

    /** 当前时间表达式为 {@code CURRENT_TIMESTAMP}。 */
    @Override
    public String nowExpr() {
        return "CURRENT_TIMESTAMP";
    }

    /** 生成 SQLite 3.24+ 的 {@code ON CONFLICT ... DO UPDATE/NOTHING} 后缀。 */
    @Override
    public String upsertSuffix(String[] conflictColumns, String[] updateColumns) {
        if (conflictColumns == null || conflictColumns.length == 0) {
            return "";
        }
        String conflicts = java.util.Arrays.stream(conflictColumns)
            .map(this::quote)
            .collect(java.util.stream.Collectors.joining(", "));
        if (updateColumns == null || updateColumns.length == 0) {
            return "ON CONFLICT (" + conflicts + ") DO NOTHING";
        }
        String assignments = java.util.Arrays.stream(updateColumns)
            .map(column -> {
                String quoted = quote(column);
                return quoted + " = excluded." + quoted;
            })
            .collect(java.util.stream.Collectors.joining(", "));
        return "ON CONFLICT (" + conflicts + ") DO UPDATE SET " + assignments;
    }
}
