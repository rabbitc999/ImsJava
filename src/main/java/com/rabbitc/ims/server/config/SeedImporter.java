package com.rabbitc.ims.server.config;

import com.rabbitc.ims.core.model.ModelCatalog;
import com.rabbitc.ims.core.service.SchemaInitializer;
import com.rabbitc.ims.db.dialect.Dialect;
import com.rabbitc.ims.db.dialect.DialectManager;
import com.rabbitc.ims.db.dialect.MySqlPolicy;
import com.rabbitc.ims.db.dialect.SqlDialect;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 一次性示例数据导入入口：清空当前库全部业务表后按元模型重建结构，再单遍解析种子脚本写入演示数据。
 *
 * <p>本操作只由 `seed.sh` / `seed.ps1` 显式触发，不进入运行配置，也不随服务启动自动执行。
 * 所有列名先经元模型白名单校验并加方言引号，所有值均通过参数绑定写入，
 * 不拼接用户输入进 SQL；控制台输出隐藏连接串中的凭据。
 */
public final class SeedImporter {

    /** 单批合并写入的最大行数，兼顾语句长度与往返次数。 */
    private static final int BATCH_ROWS = 200;

    /** 默认种子脚本路径。 */
    public static final Path DEFAULT_SEED_FILE = Path.of("seeds", "dissertation_seed.sql");

    /** 物理表名 → 模型元数据的只读索引。 */
    private static final java.util.Map<String, com.rabbitc.ims.common.meta.ModelMeta> BY_TABLE =
            buildTableIndex();

    /** 构建物理表名索引，供种子列白名单校验使用。 */
    private static java.util.Map<String, com.rabbitc.ims.common.meta.ModelMeta> buildTableIndex() {
        java.util.Map<String, com.rabbitc.ims.common.meta.ModelMeta> out = new java.util.LinkedHashMap<>();
        for (var meta : ModelCatalog.all()) {
            out.put(meta.table, meta);
        }
        return java.util.Collections.unmodifiableMap(out);
    }

    /** 工具类不允许实例化。 */
    private SeedImporter() {}

    /**
     * 命令行入口，支持 {@code --url} 与 {@code --file} 参数。
     *
     * @param args 命令行参数
     * @throws Exception 导入失败时抛出，由 shell 脚本捕获并提示
     */
    public static void main(String[] args) throws Exception {
        String urlOverride = null;
        Path file = DEFAULT_SEED_FILE;
        for (int i = 0; i < args.length; i++) {
            if ("--url".equals(args[i]) && i + 1 < args.length) {
                urlOverride = args[++i];
            } else if ("--file".equals(args[i]) && i + 1 < args.length) {
                file = Path.of(args[++i]);
            } else if ("--help".equals(args[i]) || "-h".equals(args[i])) {
                System.out.println("用法：java -cp ... com.rabbitc.ims.server.config.SeedImporter [--url 连接串] [--file 种子文件]");
                return;
            }
        }
        importSeed(urlOverride, file);
    }

    /**
     * 执行一次完整的清空、建表与种子导入。
     *
     * @param urlOverride 显式连接串，为空时依次取环境变量与配置文件
     * @param file 种子脚本路径
     * @throws Exception 连接、建表或写入失败时抛出
     */
    public static void importSeed(String urlOverride, Path file) throws Exception {
        long started = System.currentTimeMillis();
        AppConfig config = AppConfigLoader.load();
        String url = urlOverride != null && !urlOverride.isBlank()
                ? urlOverride.trim()
                : config.databaseUrl();
        if (url == null || url.isBlank()) {
            throw new IllegalStateException("未找到数据库连接地址，请通过 --url 参数、DATABASE_URL 或 config.toml 指定");
        }
        if (!Files.isRegularFile(file)) {
            throw new IllegalStateException("找不到种子数据文件：" + file);
        }
        AppBeans.JdbcConnection jdbc = AppBeans.parseJdbc(url);
        AppConfig.Dialect detected = AppConfig.Dialect.fromUrl(url);
        Dialect dialect = detected != null
                ? Dialect.valueOf(detected.name())
                : Dialect.valueOf(config.dialect().toUpperCase(Locale.ROOT));
        MySqlPolicy.setIndexKeyLimit(config.database().mysqlIndexKeyLimit());
        MySqlPolicy.setTxMode(config.database().mysqlTxMode());
        SqlDialect sql = DialectManager.implFor(dialect);
        System.out.println("[导入] 目标数据库：" + redactUrl(url));
        System.out.println("[导入] 种子数据文件：" + file);
        System.out.println("[导入] 预计耗时：纯导入通常 2～10 秒");

        try (Connection connection = DriverManager.getConnection(jdbc.url(), jdbc.user(), jdbc.password())) {
            // ---- 段落：清空业务表并重建结构与初始管理员 ----
            // MySQL 的建表与加列语句会隐式提交并持有元数据锁，逐条自动提交以尽快释放锁。
            connection.setAutoCommit(dialect == Dialect.MYSQL);
            clearTables(connection, sql);
            SchemaInitializer.initialize(connection, dialect);
            if (dialect != Dialect.MYSQL) {
                connection.commit();
            } else {
                connection.setAutoCommit(false);
            }
            System.out.println("[导入] 表结构、初始管理员与内置权限已就绪");

            // ---- 段落：单遍解析种子脚本并分批写入 ----
            List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
            int written = 0;
            int batch = 0;
            for (String raw : lines) {
                String line = raw.trim();
                if (!line.startsWith("INSERT INTO ")) {
                    continue;
                }
                writeInsert(connection, sql, dialect, line);
                written++;
                batch++;
                if (batch >= BATCH_ROWS) {
                    connection.commit();
                    batch = 0;
                }
                if (written % 2000 == 0) {
                    System.out.println("[导入] 已写入 " + written + " 条…");
                }
            }
            connection.commit();
            // ---- 段落：校验导入结果行数 ----
            long students = count(connection, sql, "dis_student");
            long papers = count(connection, sql, "dis_paper");
            long portalUsers = count(connection, sql, "sys_portal_user");
            long admins = count(connection, sql, "sys_user");
            System.out.printf("[导入] 完成：学生 %d 人、论文 %d 篇、用户侧账号 %d 个、管理员 %d 个，耗时 %.1f 秒%n",
                    students, papers, portalUsers, admins,
                    (System.currentTimeMillis() - started) / 1000.0);
            if (students != 1177 || papers != 1177 || portalUsers != 1308 || admins < 1) {
                throw new IllegalStateException("导入结果校验未通过，请检查种子数据文件是否完整");
            }
        }
    }

    /**
     * 清空全部模型对应的业务表，保留表结构由后续步骤重建。
     *
     * @param connection 数据库连接
     * @param sql 当前方言实现
     * @throws SQLException 清空失败时抛出
     */
    private static void clearTables(Connection connection, SqlDialect sql) throws SQLException {
        int cleared = 0;
        try (Statement st = connection.createStatement()) {
            for (var meta : ModelCatalog.all()) {
                try {
                    st.executeUpdate("DELETE FROM " + sql.quote(meta.table));
                    cleared++;
                } catch (SQLException ignored) {
                    // 表尚不存在时跳过，后续建表步骤会补齐。
                }
            }
        }
        System.out.println("[导入] 已清空 " + cleared + " 张表的数据");
    }

    /**
     * 解析单条 INSERT 语句并以参数绑定写入；列名只允许出现在元模型白名单中。
     *
     * @param connection 数据库连接
     * @param sql 当前方言实现
     * @param dialect 当前数据库方言
     * @param line 单条 INSERT 语句
     * @throws SQLException 写入失败时抛出
     */
    private static void writeInsert(Connection connection, SqlDialect sql, Dialect dialect, String line)
            throws SQLException {
        // ---- 定位列清单与值清单 ----
        int open = line.indexOf('(', "INSERT INTO ".length());
        int close = line.indexOf(')', open);
        int valuesAt = line.indexOf("VALUES (", close);
        if (open < 0 || close < 0 || valuesAt < 0) {
            throw new IllegalStateException("种子数据行格式异常：" + line.substring(0, Math.min(80, line.length())));
        }
        String table = line.substring("INSERT INTO ".length(), open).trim();
        List<String> columns = splitValues(line.substring(open + 1, close));
        List<String> values = splitValues(line.substring(valuesAt + "VALUES (".length(), line.length() - 2));
        if (columns.size() != values.size()) {
            throw new IllegalStateException("种子数据列数与值数不一致：" + table);
        }
        // ---- 校验模型表与列名白名单 ----
        var meta = BY_TABLE.get(table);
        if (meta == null) {
            throw new IllegalStateException("种子数据包含未知模型表：" + table);
        }
        for (String column : columns) {
            if (meta.fieldByColumn(column) == null) {
                throw new IllegalStateException("种子数据包含未知列：" + table + "." + column);
            }
        }
        // ---- 组装参数化插入语句 ----
        StringBuilder ddl = new StringBuilder("INSERT INTO ").append(sql.quote(table)).append(" (");
        StringBuilder placeholders = new StringBuilder("(");
        for (int i = 0; i < columns.size(); i++) {
            if (i > 0) {
                ddl.append(", ");
                placeholders.append(", ");
            }
            ddl.append(sql.quote(columns.get(i)));
            placeholders.append(sql.placeholder(i + 1));
        }
        ddl.append(") VALUES ").append(placeholders).append(')');
        // ---- 绑定参数并执行写入 ----
        try (PreparedStatement ps = connection.prepareStatement(ddl.toString())) {
            for (int i = 0; i < values.size(); i++) {
                bindValue(ps, i + 1, values.get(i),
                        meta.fieldByColumn(columns.get(i)), dialect);
            }
            ps.executeUpdate();
        }
    }

    /**
     * 按元数据字段类型与方言绑定种子字面量，避免文本布尔值在严格模式下写入整数列失败。
     *
     * <p>MySQL 使用 {@code TINYINT(1)} 承载布尔值，需绑定 {@code 1/0}；
     * PostgreSQL 与 SQLite 用驱动布尔或数值参数，数值与日期时间按元数据对应类型绑定。
     *
     * @param ps 预编译插入语句
     * @param index 从 1 开始的参数序号
     * @param value 已去除外层引号的字面量，{@code NULL} 表示空值
     * @param field 目标列的元数据定义
     * @param dialect 当前数据库方言
     * @throws SQLException 参数绑定失败时抛出
     */
    static void bindValue(PreparedStatement ps, int index, String value,
                          com.rabbitc.ims.common.meta.FieldDef field,
                          Dialect dialect) throws SQLException {
        if ("NULL".equals(value)) {
            ps.setNull(index, java.sql.Types.VARCHAR);
            return;
        }
        var rust = field == null ? com.rabbitc.ims.common.meta.RustType.STR : field.rust;
        switch (rust) {
            case BOOL -> {
                boolean flag = "true".equalsIgnoreCase(value) || "1".equals(value);
                if (dialect == Dialect.MYSQL) {
                    ps.setInt(index, flag ? 1 : 0);
                } else {
                    ps.setBoolean(index, flag);
                }
            }
            case INT -> ps.setInt(index, Integer.parseInt(value));
            case LONG -> ps.setLong(index, Long.parseLong(value));
            case DECIMAL -> ps.setBigDecimal(index, new java.math.BigDecimal(value));
            default -> ps.setString(index, value);
        }
    }

    /**
     * 拆分 VALUES 或列清单中的逗号分隔项，保留单引号字符串内部的逗号与转义引号。
     *
     * @param content 待拆分内容，不含外层括号
     * @return 字面量列表；字符串字面量已去掉外层引号并还原转义
     */
    static List<String> splitValues(String content) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean inQuotes = false;
        boolean quoted = false;
        for (int i = 0; i < content.length(); i++) {
            char ch = content.charAt(i);
            if (inQuotes) {
                if (ch == '\'') {
                    if (i + 1 < content.length() && content.charAt(i + 1) == '\'') {
                        current.append('\'');
                        i++;
                    } else {
                        inQuotes = false;
                    }
                } else {
                    current.append(ch);
                }
            } else if (ch == '\'') {
                // 引号前可能带分隔空格，仅在空白前缀时丢弃，不改动字符串内部内容。
                if (current.toString().isBlank()) {
                    current.setLength(0);
                }
                inQuotes = true;
                quoted = true;
            } else if (ch == ',') {
                out.add(quoted ? current.toString() : current.toString().trim());
                current.setLength(0);
                quoted = false;
            } else {
                current.append(ch);
            }
        }
        out.add(quoted ? current.toString() : current.toString().trim());
        return out;
    }

    /**
     * 统计指定表行数，用于导入结果核对。
     *
     * @param connection 数据库连接
     * @param sql 当前方言实现
     * @param table 物理表名，仅来自内部白名单
     * @return 行数
     * @throws SQLException 查询失败时抛出
     */
    private static long count(Connection connection, SqlDialect sql, String table) throws SQLException {
        try (Statement st = connection.createStatement();
             ResultSet rs = st.executeQuery("SELECT COUNT(*) FROM " + sql.quote(table))) {
            return rs.next() ? rs.getLong(1) : 0L;
        }
    }

    /**
     * 隐藏连接串中的账号与密码，仅用于屏幕提示。
     *
     * @param url 数据库连接串
     * @return 脱敏后的连接串
     */
    static String redactUrl(String url) {
        int schemeEnd = url.indexOf("://");
        if (schemeEnd < 0) {
            return url;
        }
        int at = url.indexOf('@', schemeEnd);
        if (at < 0) {
            return url;
        }
        String authority = url.substring(schemeEnd + 3, at);
        int colon = authority.lastIndexOf(':');
        String host = colon >= 0 ? authority.substring(0, colon) : authority;
        return url.substring(0, schemeEnd + 3) + host + ":***@" + url.substring(at + 1);
    }
}
