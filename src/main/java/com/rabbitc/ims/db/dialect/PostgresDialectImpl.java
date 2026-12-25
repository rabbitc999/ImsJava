package com.rabbitc.ims.db.dialect;

import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.FieldType;
import com.rabbitc.ims.common.meta.RustType;

/**
 * PostgreSQL 方言实现，无状态。
 * 双引号标识符与 {@code $n} 占位符与历史 SQL 逐字节兼容；主键固定文本类型而非原生 uuid。
 */
public final class PostgresDialectImpl implements SqlDialect {

    /** 构造无状态的 PostgreSQL 方言实现。 */
    public PostgresDialectImpl() {
    }

    /** 返回 PostgreSQL 方言标识。 */
    @Override
    public Dialect kind() {
        return Dialect.POSTGRES;
    }

    /** 双引号包裹标识符，内嵌双引号按翻倍规则转义，保留标识符大小写。 */
    @Override
    public String quote(String identifier) {
        return "\"" + identifier.replace("\"", "\"\"") + "\"";
    }

    /** 生成 {@code $1}、{@code $2} 等按序编号的占位符。 */
    @Override
    public String placeholder(int index) {
        return "$" + index;
    }

    /** 按 Rust 侧映射给出物理列类型，主键统一为 {@code VARCHAR(255) PRIMARY KEY}。 */
    @Override
    public String columnType(RustType rust, FieldDef field) {
        if (field.ty == FieldType.MODEL_ID) {
            return "VARCHAR(255) PRIMARY KEY";
        }
        // ---- 按承载类型映射 ----
        return switch (rust) {
            case STR, ENUM -> "VARCHAR(255)";
            case INT -> "INTEGER";
            case LONG -> "BIGINT";
            case DECIMAL -> "NUMERIC(18, 4)";
            case BOOL -> "BOOLEAN";
            case DATE -> "DATE";
            case DATE_TIME -> "TIMESTAMP";
            case BYTES -> "BYTEA";
        };
    }

    /** 转为无长度限制的 {@code TEXT}，避免 PostgreSQL 中 {@code CHAR} 截断内容。 */
    @Override
    public String textCast(String expr) {
        return "CAST(" + expr + " AS TEXT)";
    }

    /** 布尔字面量使用 {@code TRUE} / {@code FALSE}。 */
    @Override
    public String boolLiteral(boolean value) {
        return value ? "TRUE" : "FALSE";
    }

    /** 使用 {@code LIMIT ... OFFSET ...}，负值按 0 处理。 */
    @Override
    public String limitOffset(Long limit, Long offset) {
        StringBuilder clause = new StringBuilder();
        if (limit != null) {
            clause.append(" LIMIT ").append(Math.max(0L, limit));
        }
        if (offset != null) {
            clause.append(" OFFSET ").append(Math.max(0L, offset));
        }
        return clause.toString();
    }

    /** 当前时间表达式为 {@code CURRENT_TIMESTAMP}。 */
    @Override
    public String nowExpr() {
        return "CURRENT_TIMESTAMP";
    }

    /** 生成 {@code ON CONFLICT ... DO UPDATE/NOTHING}，冲突列需为元数据列名。 */
    @Override
    public String upsertSuffix(String[] conflictColumns, String[] updateColumns) {
        if (conflictColumns == null || conflictColumns.length == 0) {
            return "";
        }
        // ---- 冲突列与赋值列 ----
        String conflicts = java.util.Arrays.stream(conflictColumns)
            .map(this::quote)
            .collect(java.util.stream.Collectors.joining(", "));
        if (updateColumns == null || updateColumns.length == 0) {
            return "ON CONFLICT (" + conflicts + ") DO NOTHING";
        }
        String assignments = java.util.Arrays.stream(updateColumns)
            .map(column -> {
                String quoted = quote(column);
                return quoted + " = EXCLUDED." + quoted;
            })
            .collect(java.util.stream.Collectors.joining(", "));
        return "ON CONFLICT (" + conflicts + ") DO UPDATE SET " + assignments;
    }
}
