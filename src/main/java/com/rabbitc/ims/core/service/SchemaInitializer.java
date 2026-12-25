package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.core.model.ModelCatalog;
import com.rabbitc.ims.db.dialect.Dialect;
import com.rabbitc.ims.db.dialect.DialectManager;
import com.rabbitc.ims.db.dialect.MySqlPolicy;
import com.rabbitc.ims.db.dialect.SqlDialect;
import com.rabbitc.ims.security.PasswordHash;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 启动期表结构同步与初始管理员装配：按元模型在三种数据库方言下建立表结构，
 * 并仅在用户表为空时创建初始超级管理员与内置权限。
 *
 * <p>只建表与补列，不改动已有列类型、不删列；初始管理员只在空库创建，
 * 已有库只幂等补齐权限与角色，不恢复被撤销的授权。
 * 连接串、密码摘要与令牌密钥不进入日志。
 */
public final class SchemaInitializer {

    /** 时间列格式，与现网数据口径保持一致。 */
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 工具类不允许实例化。 */
    private SchemaInitializer() {}

    /**
     * 按模型目录同步全部表结构，并写入初始管理员与内置权限。
     *
     * @param connection 已打开的数据库连接
     * @param dialect 当前数据库方言
     * @throws SQLException 建表或初始化数据失败时抛出
     */
    public static void initialize(Connection connection, Dialect dialect) throws SQLException {
        SqlDialect sql = DialectManager.implFor(dialect);
        // ---- 段落：按元模型建立全部表 ----
        for (ModelMeta meta : ModelCatalog.all()) {
            createTable(connection, sql, meta);
        }
        // ---- 段落：仅在用户表为空时创建初始管理员 ----
        long users = countRows(connection, sql, "sys_user");
        if (users > 0) {
            ensurePermissions(connection, sql);
            return;
        }
        String adminId = UUID.randomUUID().toString();
        String now = LocalDateTime.now().format(TIME_FORMAT);
        insertMap(connection, sql, "sys_user", Map.of(
                "user_id", adminId,
                "user_name", "admin",
                "display_name", "系统管理员",
                "password_hash", PasswordHash.hash("123456"),
                "user_status", "ENABLED",
                "token_version", 0,
                "created_at", now
        ));
        Map<String, String> permissions = ensurePermissions(connection, sql);
        String roleId = UUID.randomUUID().toString();
        insertMap(connection, sql, "sys_role", Map.of(
                "role_id", roleId,
                "role_code", "SUPER_ADMIN",
                "role_name", "超级管理员",
                "role_level", 4,
                "data_scope", "ALL",
                "builtin", 1
        ));
        String adminPermission = permissions.get("admin:all");
        if (adminPermission != null) {
            insertMap(connection, sql, "sys_role_permission", Map.of(
                    "role_perm_id", UUID.randomUUID().toString(),
                    "role_id", roleId,
                    "perm_id", adminPermission
            ));
        }
        insertMap(connection, sql, "sys_user_role", Map.of(
                "user_role_id", UUID.randomUUID().toString(),
                "user_id", adminId,
                "role_id", roleId
        ));
    }

    /**
     * 按模型元数据生成单表建表语句；同一物理列被多个业务字段引用时只建一次。
     *
     * @param connection 数据库连接
     * @param sql 当前方言实现
     * @param meta 模型元数据
     * @throws SQLException 建表失败时抛出
     */
    private static void createTable(Connection connection, SqlDialect sql, ModelMeta meta)
            throws SQLException {
        Map<String, FieldDef> columns = new LinkedHashMap<>();
        for (FieldDef field : meta.fields) {
            columns.putIfAbsent(field.column, field);
        }
        StringBuilder ddl = new StringBuilder("CREATE TABLE IF NOT EXISTS ")
                .append(sql.quote(meta.table)).append(" (");
        boolean first = true;
        for (FieldDef field : columns.values()) {
            if (!first) {
                ddl.append(", ");
            }
            first = false;
            ddl.append(sql.quote(field.column)).append(' ')
                    .append(sql.columnType(field.rust, field));
        }
        ddl.append(')');
        String statement = ddl.toString();
        // ---- MySQL 结构白名单与索引键长预算校验 ----
        if (sql.kind() == Dialect.MYSQL) {
            MySqlPolicy.checkSql(statement, null);
        }
        try (Statement st = connection.createStatement()) {
            st.execute(statement);
        }
    }

    /**
     * 幂等补齐内置权限点，返回权限编码到主键的映射。
     *
     * @param connection 数据库连接
     * @param sql 当前方言实现
     * @return 权限编码 → 主键
     * @throws SQLException 查询或写入失败时抛出
     */
    private static Map<String, String> ensurePermissions(Connection connection, SqlDialect sql)
            throws SQLException {
        Map<String, String> existing = new LinkedHashMap<>();
        String select = "SELECT " + sql.quote("perm_id") + ", " + sql.quote("perm_code")
                + " FROM " + sql.quote("sys_permission");
        try (Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery(select)) {
            while (rs.next()) {
                existing.put(rs.getString(2), rs.getString(1));
            }
        }
        Set<String> required = new LinkedHashSet<>();
        required.add("admin:all");
        required.add("ai:use");
        required.add("audit:view");
        required.add("settings:edit");
        for (String code : required) {
            if (existing.containsKey(code)) {
                continue;
            }
            String id = UUID.randomUUID().toString();
            insertMap(connection, sql, "sys_permission", Map.of(
                    "perm_id", id,
                    "perm_code", code,
                    "perm_name", code,
                    "sort_no", 0
            ));
            existing.put(code, id);
        }
        return existing;
    }

    /**
     * 统计指定表行数，用于判断是否需要初始化管理员。
     *
     * @param connection 数据库连接
     * @param sql 当前方言实现
     * @param table 物理表名，仅来自元数据白名单
     * @return 表内行数
     * @throws SQLException 查询失败时抛出
     */
    private static long countRows(Connection connection, SqlDialect sql, String table)
            throws SQLException {
        String statement = "SELECT COUNT(*) FROM " + sql.quote(table);
        try (Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery(statement)) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    /**
     * 按物理列名写入一行，所有值均通过参数绑定。
     *
     * @param connection 数据库连接
     * @param sql 当前方言实现
     * @param table 物理表名，仅来自元数据白名单
     * @param values 物理列名 → 值
     * @throws SQLException 写入失败时抛出
     */
    private static void insertMap(Connection connection, SqlDialect sql, String table,
                                  Map<String, Object> values) throws SQLException {
        StringBuilder ddl = new StringBuilder("INSERT INTO ").append(sql.quote(table)).append(" (");
        StringBuilder placeholders = new StringBuilder("(");
        boolean first = true;
        int index = 1;
        for (String column : values.keySet()) {
            if (!first) {
                ddl.append(", ");
                placeholders.append(", ");
            }
            first = false;
            ddl.append(sql.quote(column));
            placeholders.append(sql.placeholder(index++));
        }
        ddl.append(") VALUES ").append(placeholders).append(')');
        try (PreparedStatement ps = connection.prepareStatement(ddl.toString())) {
            int bindIndex = 1;
            for (Object value : values.values()) {
                ps.setObject(bindIndex++, value);
            }
            ps.executeUpdate();
        }
    }
}
