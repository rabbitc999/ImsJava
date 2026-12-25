package com.rabbitc.ims.db.dialect;

import com.rabbitc.ims.common.ApiError;
import java.util.Locale;

/**
 * 方言管理器：记录当前方言，提供连接串协议识别与一致性校验。
 * 错误提示使用中文业务语言，仅解析协议名，绝不回显连接串中的凭据。
 */
public final class DialectManager {

    /** PostgreSQL 无状态实现单例。 */
    private static final SqlDialect POSTGRES = new PostgresDialectImpl();
    /** MySQL 无状态实现单例。 */
    private static final SqlDialect MYSQL = new MySqlDialectImpl();
    /** SQLite 无状态实现单例。 */
    private static final SqlDialect SQLITE = new SqliteDialectImpl();

    /** 当前配置的方言。 */
    private final Dialect current;

    /**
     * 以指定方言创建管理器。
     *
     * @param current 当前方言，不可为 null
     */
    public DialectManager(Dialect current) {
        if (current == null) {
            throw ApiError.badRequest("数据库方言不能为空");
        }
        this.current = current;
    }

    /** 返回指定方言的语法实现，供查询构建器无状态复用。 */
    public static SqlDialect implFor(Dialect dialect) {
        if (dialect == null) {
            throw ApiError.badRequest("数据库方言不能为空");
        }
        return switch (dialect) {
            case POSTGRES -> POSTGRES;
            case MYSQL -> MYSQL;
            case SQLITE -> SQLITE;
        };
    }

    /**
     * 根据连接串协议自动识别方言，支持 {@code postgres}/{@code postgresql}、
     * {@code mysql}/{@code mariadb} 与 {@code sqlite}/{@code sqlite3}（含 {@code :memory:}）。
     *
     * @param url 数据库连接串
     * @return 识别出的方言
     * @throws ApiError 协议无法识别时抛出中文业务错误，不回显凭据
     */
    public static Dialect fromUrl(String url) {
        String trimmed = url == null ? "" : url.trim();
        if (trimmed.equalsIgnoreCase(":memory:")) {
            return Dialect.SQLITE;
        }
        int colon = trimmed.indexOf(':');
        String scheme = (colon < 0 ? trimmed : trimmed.substring(0, colon)).toLowerCase(Locale.ROOT);
        return switch (scheme) {
            case "postgres", "postgresql" -> Dialect.POSTGRES;
            case "mysql", "mariadb" -> Dialect.MYSQL;
            case "sqlite", "sqlite3" -> Dialect.SQLITE;
            default -> throw ApiError.badRequest("无法识别数据库连接协议，仅支持 PostgreSQL、MySQL/MariaDB 与 SQLite");
        };
    }

    /** 返回当前配置的方言。 */
    public Dialect current() {
        return current;
    }

    /** 返回当前方言的语法实现。 */
    public SqlDialect implFor() {
        return implFor(current);
    }

    /**
     * 校验连接串协议是否与当前方言一致。
     *
     * @param url 数据库连接串
     * @throws ApiError 协议无法识别或与当前方言不一致时抛出中文业务错误，不回显凭据
     */
    public void validateUrl(String url) {
        Dialect detected = fromUrl(url);
        if (detected != current) {
            throw ApiError.badRequest("数据库连接协议与当前方言不一致，请检查连接地址或切换方言");
        }
    }
}
