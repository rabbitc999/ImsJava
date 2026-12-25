package com.rabbitc.ims.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.FieldType;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.ModelPermission;
import com.rabbitc.ims.common.meta.OperatorType;
import com.rabbitc.ims.common.meta.RustType;
import com.rabbitc.ims.common.meta.Validator;
import com.rabbitc.ims.db.dialect.Dialect;
import com.rabbitc.ims.db.dialect.DialectManager;
import com.rabbitc.ims.db.dialect.MySqlDialectImpl;
import com.rabbitc.ims.db.dialect.PostgresDialectImpl;
import com.rabbitc.ims.db.dialect.SqlDialect;
import com.rabbitc.ims.db.dialect.SqliteDialectImpl;
import com.rabbitc.ims.db.query.ModelRegistry;
import com.rabbitc.ims.db.query.Query;
import com.rabbitc.ims.db.query.SqlStatement;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * 方言能力、查询构建白名单与模型注册表的单元测试，对齐 Rust 侧口径。
 */
class DialectAndQueryTest {

    /** 构造测试字段，只显式指定用例关心的类型信息。 */
    private static FieldDef field(String name, String column, FieldType ty, RustType rust) {
        return new FieldDef(name, column, name, ty, 1, false, true,
            ModelPermission.STUDENT, ModelPermission.NORMAL, rust,
            null, null, null, false, Validator.NONE);
    }

    /** 构造四列的测试模型元数据，供查询与方言测试共用。 */
    private static ModelMeta meta() {
        return new ModelMeta("department", "部门", "ims_test_department", "", "${deptName}",
            ModelPermission.STUDENT, ModelPermission.NORMAL, ModelPermission.TEACHER,
            null, null, null, List.of(
                field("id", "dept_id", FieldType.MODEL_ID, RustType.STR),
                field("deptName", "dept_name", FieldType.STRING, RustType.STR),
                field("sortNo", "sort_no", FieldType.NUMBER, RustType.INT),
                field("enabled", "enabled", FieldType.BOOLEAN, RustType.BOOL)
            ));
    }

    /** 验证三方言引号转义能中和注入片段。 */
    @Test
    void quoteEscapesQuotesAndBackticks() {
        SqlDialect pg = new PostgresDialectImpl();
        SqlDialect my = new MySqlDialectImpl();
        SqlDialect sq = new SqliteDialectImpl();
        assertEquals("\"dept_name\"", pg.quote("dept_name"));
        assertEquals("\"a\"\"b\"", pg.quote("a\"b"));
        assertEquals("\"x\"\"; DROP TABLE users; --\"", pg.quote("x\"; DROP TABLE users; --"));
        assertEquals("`dept_name`", my.quote("dept_name"));
        assertEquals("`a``b`", my.quote("a`b"));
        assertEquals("`x``; DROP TABLE users; --`", my.quote("x`; DROP TABLE users; --"));
        assertEquals("\"dept_name\"", sq.quote("dept_name"));
        assertEquals("\"a\"\"\"\"b\"", sq.quote("a\"\"b"));
        assertEquals("\"\"", sq.quote(""));
        assertEquals("\"x\"\"; DROP TABLE users; --\"", sq.quote("x\"; DROP TABLE users; --"));
    }

    /** 验证编号占位符与位置占位符序列。 */
    @Test
    void placeholderSequences() {
        SqlDialect pg = new PostgresDialectImpl();
        SqlDialect my = new MySqlDialectImpl();
        SqlDialect sq = new SqliteDialectImpl();
        assertEquals(List.of("$1", "$2", "$3", "$4", "$5"),
            java.util.stream.IntStream.rangeClosed(1, 5).mapToObj(pg::placeholder).toList());
        assertEquals(List.of("?", "?", "?", "?", "?"),
            java.util.stream.IntStream.rangeClosed(1, 5).mapToObj(my::placeholder).toList());
        assertEquals(List.of("?", "?", "?", "?", "?"),
            java.util.stream.IntStream.rangeClosed(1, 5).mapToObj(sq::placeholder).toList());
    }

    /** 验证各方言分页组合与负值归零行为。 */
    @Test
    void limitOffsetClauses() {
        SqlDialect pg = new PostgresDialectImpl();
        SqlDialect my = new MySqlDialectImpl();
        SqlDialect sq = new SqliteDialectImpl();
        assertEquals(" LIMIT 10 OFFSET 20", pg.limitOffset(10L, 20L));
        assertEquals(" LIMIT 10", pg.limitOffset(10L, null));
        assertEquals(" OFFSET 20", pg.limitOffset(null, 20L));
        assertEquals("", pg.limitOffset(null, null));
        assertEquals(" LIMIT 0 OFFSET 0", pg.limitOffset(-3L, -5L));
        assertEquals(" LIMIT 20, 10", my.limitOffset(10L, 20L));
        assertEquals(" LIMIT 10", my.limitOffset(10L, null));
        assertEquals(" LIMIT 20, 18446744073709551615", my.limitOffset(null, 20L));
        assertEquals("", my.limitOffset(null, null));
        assertEquals(" LIMIT 10 OFFSET 20", sq.limitOffset(10L, 20L));
        assertEquals(" LIMIT -1 OFFSET 20", sq.limitOffset(null, 20L));
        assertEquals(" LIMIT -1 OFFSET 0", sq.limitOffset(null, -5L));
        assertEquals("", sq.limitOffset(null, null));
    }

    /** 验证三方言列类型映射与文本主键口径。 */
    @Test
    void columnTypeMappings() {
        FieldDef pk = field("id", "id", FieldType.MODEL_ID, RustType.STR);
        FieldDef normal = field("f", "f", FieldType.STRING, RustType.STR);
        Map<RustType, String> pgExpected = Map.of(
            RustType.STR, "VARCHAR(255)", RustType.ENUM, "VARCHAR(255)",
            RustType.INT, "INTEGER", RustType.LONG, "BIGINT",
            RustType.DECIMAL, "NUMERIC(18, 4)", RustType.BOOL, "BOOLEAN",
            RustType.DATE, "DATE", RustType.DATE_TIME, "TIMESTAMP", RustType.BYTES, "BYTEA");
        Map<RustType, String> myExpected = Map.of(
            RustType.STR, "VARCHAR(255)", RustType.ENUM, "VARCHAR(255)",
            RustType.INT, "INT", RustType.LONG, "BIGINT",
            RustType.DECIMAL, "DECIMAL(18, 4)", RustType.BOOL, "TINYINT(1)",
            RustType.DATE, "DATE", RustType.DATE_TIME, "DATETIME(6)", RustType.BYTES, "LONGBLOB");
        Map<RustType, String> sqExpected = Map.of(
            RustType.STR, "TEXT", RustType.ENUM, "TEXT",
            RustType.INT, "INTEGER", RustType.LONG, "INTEGER",
            RustType.DECIMAL, "NUMERIC", RustType.BOOL, "INTEGER",
            RustType.DATE, "TEXT", RustType.DATE_TIME, "TEXT", RustType.BYTES, "BLOB");
        for (RustType rust : RustType.values()) {
            assertEquals(pgExpected.get(rust), new PostgresDialectImpl().columnType(rust, normal));
            assertEquals(myExpected.get(rust), new MySqlDialectImpl().columnType(rust, normal));
            assertEquals(sqExpected.get(rust), new SqliteDialectImpl().columnType(rust, normal));
        }
        for (SqlDialect dialect : List.of(new PostgresDialectImpl(), new MySqlDialectImpl(), new SqliteDialectImpl())) {
            assertEquals("VARCHAR(255) PRIMARY KEY", dialect.columnType(RustType.STR, pk));
            assertEquals("VARCHAR(255) PRIMARY KEY", dialect.columnType(RustType.LONG, pk));
        }
    }

    /** 验证文本转换、布尔字面量和当前时间表达式。 */
    @Test
    void textCastBoolLiteralAndNowExpr() {
        assertEquals("CAST(\"t_\".\"dept_id\" AS TEXT)", new PostgresDialectImpl().textCast("\"t_\".\"dept_id\""));
        assertEquals("CAST(`t_`.`dept_id` AS CHAR)", new MySqlDialectImpl().textCast("`t_`.`dept_id`"));
        assertEquals("CAST(\"t_\".\"dept_id\" AS TEXT)", new SqliteDialectImpl().textCast("\"t_\".\"dept_id\""));
        assertEquals("TRUE", new PostgresDialectImpl().boolLiteral(true));
        assertEquals("FALSE", new PostgresDialectImpl().boolLiteral(false));
        assertEquals("1", new MySqlDialectImpl().boolLiteral(true));
        assertEquals("0", new SqliteDialectImpl().boolLiteral(false));
        assertEquals("CURRENT_TIMESTAMP", new PostgresDialectImpl().nowExpr());
        assertEquals("NOW()", new MySqlDialectImpl().nowExpr());
        assertEquals("CURRENT_TIMESTAMP", new SqliteDialectImpl().nowExpr());
    }

    /** 验证三方言 UPSERT 后缀与标识符转义。 */
    @Test
    void upsertSuffixes() {
        String[] conflicts = {"dept_id"};
        String[] updates = {"dept_name", "sort_no"};
        assertEquals("ON CONFLICT (\"dept_id\") DO UPDATE SET \"dept_name\" = EXCLUDED.\"dept_name\", \"sort_no\" = EXCLUDED.\"sort_no\"",
            new PostgresDialectImpl().upsertSuffix(conflicts, updates));
        assertEquals("ON CONFLICT (\"dept_id\") DO NOTHING",
            new PostgresDialectImpl().upsertSuffix(conflicts, new String[0]));
        assertEquals("", new PostgresDialectImpl().upsertSuffix(new String[0], updates));
        assertEquals("ON DUPLICATE KEY UPDATE `dept_name` = VALUES(`dept_name`), `sort_no` = VALUES(`sort_no`)",
            new MySqlDialectImpl().upsertSuffix(conflicts, updates));
        assertEquals("", new MySqlDialectImpl().upsertSuffix(conflicts, new String[0]));
        assertEquals("ON CONFLICT (\"dept_id\") DO UPDATE SET \"dept_name\" = excluded.\"dept_name\", \"sort_no\" = excluded.\"sort_no\"",
            new SqliteDialectImpl().upsertSuffix(conflicts, updates));
        assertEquals("ON CONFLICT (\"a\"\"b\") DO UPDATE SET \"c\"\"d\" = excluded.\"c\"\"d\"",
            new SqliteDialectImpl().upsertSuffix(new String[]{"a\"b"}, new String[]{"c\"d"}));
    }

    /** 验证连接串识别与一致性校验的中文错误不回显凭据。 */
    @Test
    void dialectManagerFromUrlAndValidateUrl() {
        assertEquals(Dialect.POSTGRES, DialectManager.fromUrl("postgresql://user:secret@localhost:5432/ims"));
        assertEquals(Dialect.POSTGRES, DialectManager.fromUrl("POSTGRES://localhost/ims"));
        assertEquals(Dialect.MYSQL, DialectManager.fromUrl("mariadb://localhost:3306/ims"));
        assertEquals(Dialect.SQLITE, DialectManager.fromUrl("sqlite::memory:"));
        assertEquals(Dialect.SQLITE, DialectManager.fromUrl(":memory:"));
        ApiError unknown = assertThrows(ApiError.class, () -> DialectManager.fromUrl("oracle://user:secret@localhost/ims"));
        assertTrue(unknown.getMessage().contains("仅支持"));
        assertFalse(unknown.getMessage().contains("secret"));
        DialectManager pg = new DialectManager(Dialect.POSTGRES);
        assertEquals(Dialect.POSTGRES, pg.current());
        assertEquals(Dialect.POSTGRES, pg.implFor().kind());
        pg.validateUrl("postgres://localhost/ims");
        ApiError mismatch = assertThrows(ApiError.class, () -> pg.validateUrl("mysql://user:secret@localhost/ims"));
        assertTrue(mismatch.getMessage().contains("不一致"));
        assertFalse(mismatch.getMessage().contains("secret"));
    }

    /** 验证 PostgreSQL 与 MySQL 查询 SQL 逐字节对齐 Rust 口径，且占位符与参数数量一致。 */
    @Test
    void queryBuildsMatchRustByteForByte() {
        ModelMeta m = meta();
        String expectedPg = "SELECT \"t_\".\"dept_id\" AS \"t_dept_id\", \"t_\".\"dept_name\" AS \"t_dept_name\", \"t_\".\"sort_no\" AS \"t_sort_no\", \"t_\".\"enabled\" AS \"t_enabled\" FROM \"ims_test_department\" AS \"t_\" WHERE LOWER(\"t_\".\"dept_name\") LIKE LOWER($1) AND \"t_\".\"sort_no\" = $2 ORDER BY \"t_\".\"sort_no\" DESC LIMIT $3 OFFSET $4";
        String expectedMy = "SELECT `t_`.`dept_id` AS `t_dept_id`, `t_`.`dept_name` AS `t_dept_name`, `t_`.`sort_no` AS `t_sort_no`, `t_`.`enabled` AS `t_enabled` FROM `ims_test_department` AS `t_` WHERE LOWER(`t_`.`dept_name`) LIKE LOWER(?) AND `t_`.`sort_no` = ? ORDER BY `t_`.`sort_no` DESC LIMIT ? OFFSET ?";
        Query pg = Query.withDialect(m, Dialect.POSTGRES)
            .whereValue("deptName", OperatorType.LIKE, "研发")
            .whereEq("sortNo", 3)
            .orderBy("sortNo", true);
        pg.limit = 10L;
        pg.offset = 20L;
        SqlStatement pgStmt = pg.build();
        assertEquals(expectedPg, pgStmt.sql());
        assertEquals(List.of("%研发%", 3, 10L, 20L), pgStmt.params());

        Query my = Query.withDialect(m, Dialect.MYSQL)
            .whereValue("deptName", OperatorType.LIKE, "研发")
            .whereEq("sortNo", 3)
            .orderBy("sortNo", true);
        my.limit = 10L;
        my.offset = 20L;
        SqlStatement myStmt = my.build();
        assertEquals(expectedMy, myStmt.sql());
        assertEquals(pgStmt.params(), myStmt.params());
        assertEquals(myStmt.sql().chars().filter(c -> c == '?').count(), myStmt.params().size());
        assertFalse(myStmt.sql().contains("\""));
        assertFalse(myStmt.sql().contains("$1"));
    }

    /** 验证未知字段静默忽略、IN 逐项绑定、SQLite 仅偏移与分组计数口径。 */
    @Test
    void unknownFieldsIgnoredAndInAndGroupedCount() {
        ModelMeta m = meta();
        Query sq = Query.withDialect(m, Dialect.SQLITE)
            .whereValue("deptName", OperatorType.LIKE, "研发")
            .whereEq("sortNo", 3)
            .inValues("deptName", List.of("A", "B"))
            .whereValue("unknown'; DROP TABLE ims_test_department; --", OperatorType.EQ, "x")
            .orderBy("nonexistent", true)
            .orderBy("sortNo", true);
        sq.limit = 10L;
        sq.offset = 20L;
        SqlStatement stmt = sq.build();
        assertEquals("SELECT \"t_\".\"dept_id\" AS \"t_dept_id\", \"t_\".\"dept_name\" AS \"t_dept_name\", \"t_\".\"sort_no\" AS \"t_sort_no\", \"t_\".\"enabled\" AS \"t_enabled\" FROM \"ims_test_department\" AS \"t_\" WHERE LOWER(\"t_\".\"dept_name\") LIKE LOWER(?) AND \"t_\".\"sort_no\" = ? AND \"t_\".\"dept_name\" IN (?, ?) ORDER BY \"t_\".\"sort_no\" DESC LIMIT ? OFFSET ?",
            stmt.sql());
        assertEquals(List.of("%研发%", 3, "A", "B", 10L, 20L), stmt.params());
        assertEquals(stmt.sql().chars().filter(c -> c == '?').count(), stmt.params().size());
        assertFalse(stmt.sql().contains("DROP TABLE"));
        assertEquals(4, sq.buildCount().params().size());
        assertEquals(4, sq.buildDelete().params().size());

        Query offsetOnly = Query.withDialect(m, Dialect.SQLITE);
        offsetOnly.offset = 20L;
        assertEquals(" LIMIT -1 OFFSET ?", offsetOnly.build().sql().substring(offsetOnly.build().sql().indexOf(" LIMIT")));
        assertEquals(List.of(20L), offsetOnly.build().params());

        Query grouped = Query.withDialect(m, Dialect.MYSQL);
        grouped.groupBy.add("`t_`.`enabled`");
        String countSql = grouped.buildCount().sql();
        assertTrue(countSql.contains("SELECT COUNT(*) FROM (SELECT `t_`.`dept_id` FROM `ims_test_department` AS `t_`"));
        assertTrue(countSql.contains(" GROUP BY `t_`.`enabled`, `t_`.`dept_id`, `t_`.`dept_name`, `t_`.`sort_no`"));
        assertTrue(countSql.endsWith(") AS `t_count`"));
    }

    /** 验证 INSERT / UPDATE / UPSERT 语句构造与参数顺序一致。 */
    @Test
    void buildInsertUpdateUpsert() {
        ModelMeta m = meta();
        Query query = Query.withDialect(m, Dialect.POSTGRES);
        SqlStatement insert = query.buildInsert(Map.of("id", "d1", "deptName", "研发", "sortNo", 1));
        assertEquals("INSERT INTO \"ims_test_department\" (\"dept_id\", \"dept_name\", \"sort_no\") VALUES ($1, $2, $3)",
            insert.sql());
        assertEquals(List.of("d1", "研发", 1), insert.params());
        assertEquals(insert.sql().chars().filter(c -> c == '$').count(), insert.params().size());

        SqlStatement update = query.buildUpdate("d1", Map.of("deptName", "研发部", "enabled", true));
        assertEquals("UPDATE \"ims_test_department\" SET \"dept_name\" = $1, \"enabled\" = $2 WHERE \"dept_id\" = $3",
            update.sql());
        assertEquals(List.of("研发部", true, "d1"), update.params());
        assertEquals("", query.buildUpdate("d1", Map.of("id", "d2")).sql());

        SqlStatement upsert = Query.withDialect(m, Dialect.MYSQL)
            .buildUpsert(Map.of("id", "d1", "deptName", "研发", "sortNo", 1));
        assertEquals("INSERT INTO `ims_test_department` (`dept_id`, `dept_name`, `sort_no`) VALUES (?, ?, ?) ON DUPLICATE KEY UPDATE `dept_name` = VALUES(`dept_name`), `sort_no` = VALUES(`sort_no`)",
            upsert.sql());
        assertEquals(3, upsert.params().size());
    }

    /** 验证通用 Mapper 参数 Map 中仅含白名单引号标识符。 */
    @Test
    void mapperParamsContainWhitelistedIdentifiersOnly() {
        ModelMeta m = meta();
        Query q = Query.withDialect(m, Dialect.MYSQL)
            .whereValue("deptName", OperatorType.STARTS_WITH, "研")
            .whereValue("enabled", OperatorType.IS_NOT_NULL, null)
            .whereValue("unknown", OperatorType.EQ, "x")
            .orderBy("sortNo", false);
        q.limit = 10L;
        q.offset = 20L;
        Map<String, Object> params = q.toSelectParams();
        assertEquals("`ims_test_department`", params.get("table"));
        assertEquals("`t_`", params.get("alias"));
        assertEquals(2, ((List<?>) params.get("whereClauses")).size());
        assertEquals("`t_`.`sort_no` ASC", params.get("orderByClause"));
        assertEquals(10L, params.get("limit"));
        assertEquals(20L, params.get("offset"));
        Map<String, Object> upsert = Query.upsertParams(m, new SqliteDialectImpl(),
            Map.of("id", "d1", "deptName", "研发"));
        assertEquals("\"dept_id\"", upsert.get("conflictColumns"));
        assertEquals(List.of("\"dept_name\""), upsert.get("updateColumns"));
    }

    /** 验证模型注册表查找与内部表区分。 */
    @Test
    void modelRegistryLookups() {
        ModelMeta dept = meta();
        ModelMeta setting = new ModelMeta("sysSetting", "系统设置", "sys_setting", "", "",
            ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN,
            null, null, null, List.of(field("id", "id", FieldType.MODEL_ID, RustType.STR)));
        ModelMeta aiSkill = new ModelMeta("aiSkill", "技能", "ai_skill", "", "",
            ModelPermission.TEACHER, ModelPermission.TEACHER, ModelPermission.TEACHER,
            null, null, null, List.of(field("id", "id", FieldType.MODEL_ID, RustType.STR)));
        ModelRegistry registry = new ModelRegistry(List.of(dept, setting, aiSkill), false);
        assertEquals(3, registry.all().size());
        assertEquals(List.of("department"), registry.exposedKeys());
        assertEquals(dept, registry.require("department"));
        assertEquals(setting, registry.requireInternal("sysSetting"));
        assertEquals(setting, registry.get("sysSetting"));
        assertEquals("系统管理", ModelRegistry.groupOf(setting));
        assertEquals(ApiError.class, assertThrows(ApiError.class, () -> registry.require("sysSetting")).getClass());
        assertEquals(ApiError.class, assertThrows(ApiError.class, () -> registry.requireInternal("missing")).getClass());
        assertEquals(404, assertThrows(ApiError.class, () -> registry.requireInternal("missing")).status());

        ModelRegistry registryAi = new ModelRegistry(List.of(dept, aiSkill), true);
        assertEquals(List.of("aiSkill", "department"), registryAi.exposedKeys());
    }
}
