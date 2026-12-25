package com.rabbitc.ims.db.query;

import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.FieldType;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.OperatorType;
import com.rabbitc.ims.common.meta.RustType;
import com.rabbitc.ims.db.dialect.Dialect;
import com.rabbitc.ims.db.dialect.DialectManager;
import com.rabbitc.ims.db.dialect.SqlDialect;
import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 元数据驱动的 SQL 查询构建器与通用 Mapper 参数构造器。
 * 表名、列名全部来自 {@link ModelMeta}，表别名固定 {@code t_} 前缀，所有值走参数占位符绑定；
 * 不提供任何直接拼接用户输入的入口，未知字段静默忽略。
 * 对齐 Rust 侧 {@code crates/ims-db/src/query.rs} 的语句口径，并提供三套通用 Mapper 所需的 Map 参数。
 */
public final class Query {

    /** 主表固定别名，与 Rust 侧 {@code MAIN_ALIAS} 保持一致。 */
    public static final String MAIN_ALIAS = "t_";

    /** 本查询对应的模型元数据。 */
    public final ModelMeta meta;
    /** 本查询使用的 SQL 方言，默认 PostgreSQL。 */
    private Dialect dialect;
    /** 过滤条件列表。 */
    public final List<Condition> conditions = new ArrayList<>();
    /** 排序项列表。 */
    public final List<OrderBy> orders = new ArrayList<>();
    /** 连表 SQL 片段，由服务层基于元数据与当前方言构造。 */
    public final List<String> joins = new ArrayList<>();
    /** 自定义分组 SQL 片段，构建时会自动补齐全部非聚合列。 */
    public final List<String> groupBy = new ArrayList<>();
    /** 扩展选择列，如聚合表达式。 */
    public final List<ExtraSelect> extraSelects = new ArrayList<>();
    /** 行数上限，null 表示不限制。 */
    public Long limit;
    /** 起始偏移，null 表示不限制。 */
    public Long offset;

    /**
     * 构造空查询，默认 PostgreSQL 方言并选中全部真实列。
     *
     * @param meta 模型元数据，不可为 null
     */
    private Query(ModelMeta meta, Dialect dialect) {
        if (meta == null || dialect == null) {
            throw new IllegalArgumentException("模型元数据与数据库方言不能为空");
        }
        this.meta = meta;
        this.dialect = dialect;
    }

    /** 为指定模型创建默认 PostgreSQL 方言的空查询。 */
    public static Query of(ModelMeta meta) {
        return new Query(meta, Dialect.POSTGRES);
    }

    /** 以指定方言创建空查询。 */
    public static Query withDialect(ModelMeta meta, Dialect dialect) {
        return new Query(meta, dialect);
    }

    /** 返回当前方言种类。 */
    public Dialect dialect() {
        return dialect;
    }

    /** 切换当前方言，便于复用同一查询描述；不影响其他 Query 实例。 */
    public Query setDialect(Dialect dialect) {
        if (dialect == null) {
            throw new IllegalArgumentException("数据库方言不能为空");
        }
        this.dialect = dialect;
        return this;
    }

    /** 返回当前方言的语法实现。 */
    public SqlDialect dialectImpl() {
        return DialectManager.implFor(dialect);
    }

    /** 返回当前方言下带引号的主表别名。 */
    public String quotedAlias() {
        return dialectImpl().quote(MAIN_ALIAS);
    }

    // ---- 条件与排序 ----

    /** 追加过滤条件，按字段名或物理列名解析；未知字段或空值直接忽略。 */
    public Query whereValue(String fieldNameOrColumn, OperatorType op, Object value) {
        FieldDef field = meta.resolve(fieldNameOrColumn);
        if (field == null || op == null) {
            return this;
        }
        if (op.needsValue() && isBlank(value)) {
            return this;
        }
        conditions.add(new Condition(field.column, op, value));
        return this;
    }

    /** 追加等值过滤条件。 */
    public Query whereEq(String fieldNameOrColumn, Object value) {
        return whereValue(fieldNameOrColumn, OperatorType.EQ, value);
    }

    /** 追加 IN 过滤条件，每个元素单独绑定一个占位符；空集合不生成条件。 */
    public Query inValues(String fieldNameOrColumn, Collection<?> values) {
        FieldDef field = meta.resolve(fieldNameOrColumn);
        if (field == null || values == null || values.isEmpty()) {
            return this;
        }
        conditions.add(new Condition(field.column, OperatorType.IN, List.copyOf(values)));
        return this;
    }

    /** 追加排序项，未知字段忽略。 */
    public Query orderBy(String fieldNameOrColumn, boolean desc) {
        FieldDef field = meta.resolve(fieldNameOrColumn);
        if (field != null) {
            orders.add(new OrderBy(field.column, desc));
        }
        return this;
    }

    // ---- DML 语句生成 ----

    /** 生成完整 SELECT 语句，分组时自动补齐所有非聚合选择列。 */
    public SqlStatement build() {
        SqlDialect sqlDialect = dialectImpl();
        StringBuilder sql = new StringBuilder("SELECT ");
        sql.append(selectColumns());
        appendFrom(sql);
        List<Object> params = new ArrayList<>();
        appendWhere(sql, params);
        appendGroupBy(sql);
        appendOrderAndPage(sql, params);
        return new SqlStatement(sql.toString(), params);
    }

    /** 生成总数语句；有分组时套一层子查询统计分组数，保证总数与结果行数一致。 */
    public SqlStatement buildCount() {
        SqlDialect sqlDialect = dialectImpl();
        StringBuilder sql = new StringBuilder();
        List<Object> params = new ArrayList<>();
        if (groupBy.isEmpty()) {
            sql.append("SELECT COUNT(*)");
            appendFrom(sql);
            appendWhere(sql, params);
        } else {
            sql.append("SELECT COUNT(*) FROM (SELECT ")
                .append(quotedAlias()).append('.').append(sqlDialect.quote(meta.idColumn()));
            appendFrom(sql);
            appendWhere(sql, params);
            appendGroupBy(sql);
            sql.append(") AS ").append(sqlDialect.quote("t_count"));
        }
        return new SqlStatement(sql.toString(), params);
    }

    /** 生成按条件删除语句；有连表时改按主键子查询定位，避免数据库禁止顶层 DELETE 连表。 */
    public SqlStatement buildDelete() {
        SqlDialect sqlDialect = dialectImpl();
        String table = sqlDialect.quote(meta.table);
        String alias = quotedAlias();
        String idExpr = alias + "." + sqlDialect.quote(meta.idColumn());
        StringBuilder sql = new StringBuilder("DELETE FROM ").append(table);
        List<Object> params = new ArrayList<>();
        if (joins.isEmpty()) {
            sql.append(" AS ").append(alias);
            appendWhere(sql, params);
        } else {
            sql.append(" WHERE ").append(idExpr).append(" IN (SELECT ").append(idExpr);
            appendFrom(sql);
            appendWhere(sql, params);
            sql.append(')');
        }
        return new SqlStatement(sql.toString(), params);
    }

    /**
     * 按元数据白名单生成 INSERT 语句。
     * 主键缺失时自动生成 UUID，固定字段与空值列跳过；与 Rust 侧会话层写入口径一致。
     */
    public SqlStatement buildInsert(Map<String, Object> row) {
        SqlDialect sqlDialect = dialectImpl();
        String id = resolveId(row);
        List<String> columns = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        // ---- 逐列校验并绑定 ----
        for (FieldDef field : meta.columnFields()) {
            if (field.fixed && field.ty != FieldType.MODEL_ID) {
                continue;
            }
            Object raw = field.ty == FieldType.MODEL_ID ? id : (row == null ? null : row.get(field.name));
            if (isBlank(raw)) {
                continue;
            }
            columns.add(sqlDialect.quote(field.column));
            params.add(raw);
        }
        String placeholders = placeholders(params.size());
        String sql = "INSERT INTO " + sqlDialect.quote(meta.table)
            + " (" + String.join(", ", columns) + ") VALUES (" + placeholders + ")";
        return new SqlStatement(sql, params);
    }

    /**
     * 按元数据白名单生成 UPDATE 语句；主键与固定字段始终跳过。
     * 无更新字段时返回空 SQL，调用方应据此直接返回 0 行受影响。
     */
    public SqlStatement buildUpdate(String id, Map<String, Object> row) {
        SqlDialect sqlDialect = dialectImpl();
        List<String> assignments = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        // ---- 逐列校验并绑定 ----
        for (FieldDef field : meta.columnFields()) {
            if (field.ty == FieldType.MODEL_ID || field.fixed) {
                continue;
            }
            if (row == null || !row.containsKey(field.name)) {
                continue;
            }
            Object raw = row.get(field.name);
            params.add(isBlank(raw) ? null : raw);
            assignments.add(sqlDialect.quote(field.column) + " = " + sqlDialect.placeholder(params.size()));
        }
        if (assignments.isEmpty()) {
            return new SqlStatement("", List.of());
        }
        params.add(id == null ? "" : id);
        String sql = "UPDATE " + sqlDialect.quote(meta.table)
            + " SET " + String.join(", ", assignments)
            + " WHERE " + sqlDialect.quote(meta.idColumn()) + " = " + sqlDialect.placeholder(params.size());
        return new SqlStatement(sql, params);
    }

    /** 按元数据白名单生成 UPSERT 语句，冲突列取主键，更新列取其余已绑定列。 */
    public SqlStatement buildUpsert(Map<String, Object> row) {
        SqlDialect sqlDialect = dialectImpl();
        String id = resolveId(row);
        List<String> columns = new ArrayList<>();
        List<String> rawColumns = new ArrayList<>();
        List<Object> params = new ArrayList<>();
        // ---- 逐列校验并绑定 ----
        for (FieldDef field : meta.columnFields()) {
            if (field.fixed && field.ty != FieldType.MODEL_ID) {
                continue;
            }
            Object raw = field.ty == FieldType.MODEL_ID ? id : (row == null ? null : row.get(field.name));
            if (isBlank(raw)) {
                continue;
            }
            rawColumns.add(field.column);
            columns.add(sqlDialect.quote(field.column));
            params.add(raw);
        }
        StringBuilder sql = new StringBuilder("INSERT INTO ")
            .append(sqlDialect.quote(meta.table))
            .append(" (").append(String.join(", ", columns))
            .append(") VALUES (").append(placeholders(params.size())).append(')');
        List<String> updateColumns = rawColumns.stream()
            .filter(column -> !column.equalsIgnoreCase(meta.idColumn()))
            .toList();
        String suffix = sqlDialect.upsertSuffix(new String[]{meta.idColumn()}, updateColumns.toArray(String[]::new));
        if (!suffix.isEmpty()) {
            sql.append(' ').append(suffix);
        }
        return new SqlStatement(sql.toString(), params);
    }

    // ---- 通用 Mapper 参数构造 ----

    /** 构造 selectByConditions / countByConditions 所需的安全 Map 参数，供三套 XML 共用。 */
    public static Map<String, Object> selectParams(Query query) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("table", query.dialectImpl().quote(query.meta.table));
        params.put("alias", query.quotedAlias());
        params.put("selectColumns", query.selectColumns());
        params.put("whereClauses", query.whereClauses());
        params.put("orderByClause", query.orderByClause());
        params.put("limit", query.limit);
        params.put("offset", query.offset);
        return params;
    }

    /** 构造 insertOne 所需的安全 Map 参数，令牌化的列名均来自元数据白名单。 */
    public static Map<String, Object> insertParams(ModelMeta meta, SqlDialect dialect, Map<String, Object> row) {
        SqlDialect sqlDialect = dialect;
        String id = resolveId(meta, row);
        List<String> columns = new ArrayList<>();
        List<Object> values = new ArrayList<>();
        for (FieldDef field : meta.columnFields()) {
            if (field.fixed && field.ty != FieldType.MODEL_ID) {
                continue;
            }
            Object raw = field.ty == FieldType.MODEL_ID ? id : (row == null ? null : row.get(field.name));
            if (isBlank(raw)) {
                continue;
            }
            columns.add(sqlDialect.quote(field.column));
            values.add(raw);
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("table", sqlDialect.quote(meta.table));
        params.put("columns", columns);
        params.put("values", values);
        return params;
    }

    /** 构造 updateOneById 所需的安全 Map 参数。 */
    public static Map<String, Object> updateParams(ModelMeta meta, SqlDialect dialect, String id, Map<String, Object> row) {
        SqlDialect sqlDialect = dialect;
        List<SetClause> setClauses = new ArrayList<>();
        for (FieldDef field : meta.columnFields()) {
            if (field.ty == FieldType.MODEL_ID || field.fixed) {
                continue;
            }
            if (row == null || !row.containsKey(field.name)) {
                continue;
            }
            Object raw = row.get(field.name);
            setClauses.add(new SetClause(sqlDialect.quote(field.column), isBlank(raw) ? null : raw));
        }
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("table", sqlDialect.quote(meta.table));
        params.put("setClauses", setClauses);
        params.put("idColumn", sqlDialect.quote(meta.idColumn()));
        params.put("idValue", id == null ? "" : id);
        return params;
    }

    /** 构造 deleteOneById / selectOneById 所需的安全 Map 参数。 */
    public static Map<String, Object> idParams(ModelMeta meta, SqlDialect dialect, String id) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("table", dialect.quote(meta.table));
        params.put("alias", dialect.quote(MAIN_ALIAS));
        params.put("selectColumns", staticSelectColumns(meta, dialect));
        params.put("idColumn", dialect.quote(meta.idColumn()));
        params.put("idValue", id == null ? "" : id);
        return params;
    }

    /** 构造 upsertOne 所需的安全 Map 参数，冲突列与更新列均由元数据白名单生成。 */
    public static Map<String, Object> upsertParams(ModelMeta meta, SqlDialect dialect, Map<String, Object> row) {
        Map<String, Object> params = new LinkedHashMap<>(insertParams(meta, dialect, row));
        Object rawColumns = params.get("columns");
        List<String> updateColumns = new ArrayList<>();
        String conflict = dialect.quote(meta.idColumn());
        if (rawColumns instanceof List<?> quotedColumns) {
            for (Object item : quotedColumns) {
                String quoted = String.valueOf(item);
                if (!quoted.equalsIgnoreCase(conflict)) {
                    updateColumns.add(quoted);
                }
            }
        }
        params.put("conflictColumns", conflict);
        params.put("updateColumns", updateColumns);
        return params;
    }

    /** 使用当前查询的方言与元数据构造 selectByConditions 的 Map 参数。 */
    public Map<String, Object> toSelectParams() {
        return selectParams(this);
    }

    /** 使用当前查询的方言与元数据构造 updateOneById 的 Map 参数。 */
    public Map<String, Object> toUpdateParams(String id, Map<String, Object> row) {
        return updateParams(meta, dialectImpl(), id, row);
    }

    // ---- 子句拼装 ----

    /** 生成选择列片段，统一输出 {@code t_<column>} 别名供结果行还原字段名。 */
    private String selectColumns() {
        return staticSelectColumns(meta, dialectImpl(), extraSelects);
    }

    /** 基于元数据与方言静态生成选择列片段。 */
    private static String staticSelectColumns(ModelMeta meta, SqlDialect dialect) {
        return staticSelectColumns(meta, dialect, List.of());
    }

    /** 基于元数据、方言与扩展选择列生成选择列片段。 */
    private static String staticSelectColumns(ModelMeta meta, SqlDialect dialect, List<ExtraSelect> extras) {
        String alias = dialect.quote(MAIN_ALIAS);
        List<String> items = new ArrayList<>();
        for (FieldDef field : meta.columnFields()) {
            items.add(alias + "." + dialect.quote(field.column)
                + " AS " + dialect.quote(selectAlias(field.column)));
        }
        for (ExtraSelect extra : extras) {
            items.add(extra.expression() + " AS " + dialect.quote(normalizeSelectAlias(extra.alias())));
        }
        return String.join(", ", items);
    }

    /** 追加 FROM 与连表片段。 */
    private void appendFrom(StringBuilder sql) {
        sql.append(" FROM ").append(dialectImpl().quote(meta.table))
            .append(" AS ").append(quotedAlias());
        for (String join : joins) {
            sql.append(' ').append(join);
        }
    }

    /** 按操作符生成 WHERE 子句；模糊匹配忽略大小写，IN 列表逐项绑定参数。 */
    private void appendWhere(StringBuilder sql, List<Object> params) {
        List<String> clauses = whereClausesSql(params);
        if (!clauses.isEmpty()) {
            sql.append(" WHERE ").append(String.join(" AND ", clauses));
        }
    }

    /** 生成供直接执行语句使用的 WHERE 片段，并同步登记绑定参数。 */
    private List<String> whereClausesSql(List<Object> params) {
        SqlDialect sqlDialect = dialectImpl();
        String alias = quotedAlias();
        List<String> clauses = new ArrayList<>();
        // ---- 逐条件生成片段 ----
        for (Condition cond : conditions) {
            FieldDef field = meta.resolve(cond.field());
            if (field == null) {
                continue;
            }
            String columnExpr = alias + "." + sqlDialect.quote(field.column);
            OperatorType op = cond.op();
            String clause = switch (op) {
                case IS_NULL -> columnExpr + " IS NULL";
                case IS_NOT_NULL -> columnExpr + " IS NOT NULL";
                case LIKE, NOT_LIKE, STARTS_WITH, ENDS_WITH -> {
                    String keyword = op == OperatorType.NOT_LIKE ? "NOT LIKE" : "LIKE";
                    String pattern = op.decorate(textOf(cond.value()));
                    String placeholder = pushParam(params, pattern);
                    yield "LOWER(" + columnExpr + ") " + keyword + " LOWER(" + placeholder + ")";
                }
                case IN, NOT_IN -> {
                    List<Object> items = inItems(field, cond.value());
                    if (items.isEmpty()) {
                        yield null;
                    }
                    List<String> placeholders = new ArrayList<>();
                    for (Object item : items) {
                        placeholders.add(pushParam(params, item));
                    }
                    yield columnExpr + " " + (op == OperatorType.IN ? "IN" : "NOT IN")
                        + " (" + String.join(", ", placeholders) + ")";
                }
                default -> {
                    Object value = cond.value() instanceof String text
                        ? coerceValue(field.rust, text)
                        : cond.value();
                    yield columnExpr + " " + op.symbol() + " " + pushParam(params, value);
                }
            };
            if (clause != null) {
                clauses.add(clause);
            }
        }
        return clauses;
    }

    /** 生成供通用 Mapper XML 投递的安全 WHERE 条件列表。 */
    private List<WhereClause> whereClauses() {
        SqlDialect sqlDialect = dialectImpl();
        String alias = quotedAlias();
        List<WhereClause> clauses = new ArrayList<>();
        // ---- 逐条件生成对象 ----
        for (Condition cond : conditions) {
            FieldDef field = meta.resolve(cond.field());
            if (field == null) {
                continue;
            }
            String columnExpr = alias + "." + sqlDialect.quote(field.column);
            OperatorType op = cond.op();
            switch (op) {
                case IS_NULL, IS_NOT_NULL -> clauses.add(WhereClause.nullCheck(columnExpr, op));
                case LIKE, NOT_LIKE, STARTS_WITH, ENDS_WITH ->
                    clauses.add(WhereClause.textMatch(columnExpr, op, textOf(cond.value())));
                case IN, NOT_IN -> {
                    List<Object> items = inItems(field, cond.value());
                    if (!items.isEmpty()) {
                        clauses.add(WhereClause.in(columnExpr, op, items));
                    }
                }
                default -> clauses.add(WhereClause.comparison(columnExpr, op,
                    cond.value() instanceof String text ? coerceValue(field.rust, text) : cond.value()));
            }
        }
        return clauses;
    }

    /** 硬规则：GROUP BY 必须覆盖全部非聚合选择列，避免数据库拒绝分组查询。 */
    private void appendGroupBy(StringBuilder sql) {
        if (groupBy.isEmpty()) {
            return;
        }
        SqlDialect sqlDialect = dialectImpl();
        String alias = quotedAlias();
        List<String> groups = new ArrayList<>(groupBy);
        for (FieldDef field : meta.columnFields()) {
            if (field.ty == FieldType.ASSOCIATION_MODEL || field.ty == FieldType.AGGREGATION) {
                continue;
            }
            String expr = alias + "." + sqlDialect.quote(field.column);
            if (!groups.contains(expr)) {
                groups.add(expr);
            }
        }
        for (ExtraSelect extra : extraSelects) {
            String expr = extra.expression();
            if (!isAggregate(expr) && !groups.contains(expr)) {
                groups.add(expr);
            }
        }
        if (!groups.isEmpty()) {
            sql.append(" GROUP BY ").append(String.join(", ", groups));
        }
    }

    /** 生成 ORDER BY 片段，聚合列排序不加表别名。 */
    private String orderByClause() {
        if (orders.isEmpty()) {
            return "";
        }
        SqlDialect sqlDialect = dialectImpl();
        String alias = quotedAlias();
        List<String> items = new ArrayList<>();
        for (OrderBy order : orders) {
            FieldDef field = meta.fieldByColumn(order.field());
            String expr = field != null && field.ty == FieldType.AGGREGATION
                ? sqlDialect.quote(order.field())
                : alias + "." + sqlDialect.quote(order.field());
            items.add(expr + (order.desc() ? " DESC" : " ASC"));
        }
        return String.join(", ", items);
    }

    /** 追加排序与分页；分页值同样走占位符绑定，SQLite 仅偏移时补 {@code LIMIT -1}。 */
    private void appendOrderAndPage(StringBuilder sql, List<Object> params) {
        String orderClause = orderByClause();
        if (!orderClause.isEmpty()) {
            sql.append(" ORDER BY ").append(orderClause);
        }
        if (limit != null) {
            sql.append(" LIMIT ").append(pushParam(params, limit));
        } else if (offset != null && dialect == Dialect.SQLITE) {
            // SQLite 不允许单独写 OFFSET，用 LIMIT -1 表示不限制行数，偏移量仍走参数绑定。
            sql.append(" LIMIT -1");
        }
        if (offset != null) {
            sql.append(" OFFSET ").append(pushParam(params, offset));
        }
    }

    // ---- 辅助方法 ----

    /** 登记参数并返回当前方言的占位符，保证占位符与参数顺序一一对应。 */
    private String pushParam(List<Object> params, Object value) {
        params.add(value);
        return dialectImpl().placeholder(params.size());
    }

    /** 按已绑定参数个数生成占位符序列。 */
    private String placeholders(int count) {
        List<String> items = new ArrayList<>();
        for (int i = 1; i <= count; i++) {
            items.add(dialectImpl().placeholder(i));
        }
        return String.join(", ", items);
    }

    /** 生成选择列别名 {@code t_<column>}。 */
    public static String selectAlias(String column) {
        return MAIN_ALIAS + column;
    }

    /** 生成当前方言下带引号的主表别名，兼容静态调用。 */
    public static String quotedAlias(Dialect dialect) {
        return DialectManager.implFor(dialect).quote(MAIN_ALIAS);
    }

    /** 从行数据解析主键文本，缺失时生成新的 UUID。 */
    private String resolveId(Map<String, Object> row) {
        return resolveId(meta, row);
    }

    /** 从行数据解析主键文本，缺失时生成新的 UUID。 */
    private static String resolveId(ModelMeta meta, Map<String, Object> row) {
        Object raw = row == null ? null : row.get(meta.idField().name);
        String text = raw == null ? "" : String.valueOf(raw).trim();
        return text.isEmpty() ? UUID.randomUUID().toString() : text;
    }

    /** 判断值是否为空（null 或空白字符串）。 */
    private static boolean isBlank(Object value) {
        return value == null || (value instanceof String text && text.trim().isEmpty());
    }

    /** 将任意值转为文本用于模糊匹配与 IN 列表拆分。 */
    private static String textOf(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 解析 IN / NOT IN 的候选值，兼容逗号分隔文本与集合入参。 */
    private static List<Object> inItems(FieldDef field, Object raw) {
        List<String> texts = new ArrayList<>();
        if (raw instanceof String text) {
            for (String part : text.split(",", -1)) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    texts.add(trimmed);
                }
            }
        } else if (raw instanceof Collection<?> collection) {
            for (Object item : collection) {
                String value = textOf(item).trim();
                if (!value.isEmpty()) {
                    texts.add(value);
                }
            }
        }
        List<Object> result = new ArrayList<>();
        for (String text : texts) {
            result.add(coerceValue(field.rust, text));
        }
        return result;
    }

    /** 按字段承载类型把文本条件值转成对应的数据库参数，避免数值列与文本参数比较失败。 */
    private static Object coerceValue(RustType rust, String text) {
        try {
            return switch (rust) {
                case INT -> Integer.valueOf(Integer.parseInt(text.trim()));
                case LONG -> Long.valueOf(Long.parseLong(text.trim()));
                case DECIMAL -> new BigDecimal(text.trim());
                case BOOL -> parseBool(text.trim());
                default -> text;
            };
        } catch (NumberFormatException ignored) {
            return text;
        }
    }

    /** 把常见布尔文本转为 Boolean，无法识别时原样保留文本。 */
    private static Object parseBool(String text) {
        return switch (text.toLowerCase(Locale.ROOT)) {
            case "true", "1", "yes" -> Boolean.TRUE;
            case "false", "0", "no" -> Boolean.FALSE;
            default -> text;
        };
    }

    /** 为扩展选择列统一补 {@code t_} 前缀，已带前缀的别名保持原样。 */
    private static String normalizeSelectAlias(String alias) {
        return alias.startsWith(MAIN_ALIAS) ? alias : selectAlias(alias);
    }

    /** 通过常见聚合函数关键字判断表达式是否属于聚合项。 */
    private static boolean isAggregate(String expr) {
        String upper = expr.toUpperCase(Locale.ROOT);
        return upper.contains("COUNT(") || upper.contains("SUM(") || upper.contains("AVG(")
            || upper.contains("MAX(") || upper.contains("MIN(");
    }
}
