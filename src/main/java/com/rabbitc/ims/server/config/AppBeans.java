package com.rabbitc.ims.server.config;

import com.rabbitc.ims.core.model.ModelCatalog;
import com.rabbitc.ims.db.dialect.Dialect;
import com.rabbitc.ims.db.dialect.MySqlPolicy;
import com.rabbitc.ims.db.query.ModelRegistry;
import com.rabbitc.ims.security.TokenService;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import javax.sql.DataSource;
import java.net.URI;

/**
 * 运行期核心 Bean 装配：由统一配置推导数据源、SQL 方言、令牌服务与模型注册表。
 *
 * <p>只读取 config.toml 与环境变量，不读取种子配置；连接串、密钥等敏感信息不进入日志。
 */
@Configuration
public class AppBeans {

    /** 内部日志器，仅输出非敏感装配摘要。 */
    private static final Logger LOG = LoggerFactory.getLogger(AppBeans.class);

    /** 创建装配配置对象。 */
    public AppBeans() {}

    /**
     * 按配置方言提供唯一的方言 Bean，驱动三套 MyBatis 通用 Mapper 的分派。
     *
     * @param config 全局配置
     * @return 当前数据库方言
     */
    @Bean
    public Dialect dialect(AppConfig config) {
        // 连接串协议优先，方便通过 DATABASE_URL 在本地切换三套方言通用 Mapper。
        AppConfig.Dialect detected = config.detectDialectFromUrl();
        AppConfig.Dialect parsed = detected != null
                ? detected : AppConfig.Dialect.fromName(config.dialect());
        // ---- 段落：初始化 MySQL 专属策略（键长上限与事务模式） ----
        MySqlPolicy.setIndexKeyLimit(config.database().mysqlIndexKeyLimit());
        MySqlPolicy.setTxMode(config.database().mysqlTxMode());
        return parsed == null ? Dialect.POSTGRES : Dialect.valueOf(parsed.name());
    }

    /**
     * 按配置提供令牌签名服务。
     *
     * @param config 全局配置
     * @return 令牌服务
     */
    @Bean
    public TokenService tokenService(AppConfig config) {
        AppConfig.AuthConfig auth = config.auth();
        return new TokenService(auth.secret(), auth.tokenTtlHours());
    }

    /**
     * 登记全部模型元数据，驱动建表、菜单与通用数据接口。
     *
     * @param config 全局配置
     * @param dialect 当前方言
     * @return 模型注册表
     */
    @Bean
    public ModelRegistry modelRegistry(AppConfig config, Dialect dialect) {
        boolean aiAvailable = config.ai().available();
        return new ModelRegistry(ModelCatalog.all(), aiAvailable);
    }

    /**
     * 从配置连接串构造 JDBC 数据源；未配置时回退到本地 SQLite 文件库以便开箱运行。
     *
     * @param config 全局配置
     * @return 数据源
     */
    @Bean
    public DataSource dataSource(AppConfig config) {
        String url = config.databaseUrl();
        HikariConfig hikari = new HikariConfig();
        hikari.setPoolName("ims-pool");
        hikari.setMaximumPoolSize(Math.max(1, config.database().maxConnections()));
        hikari.setConnectionTimeout(Math.max(1, config.database().connectTimeoutSecs()) * 1000L);
        if (url == null || url.isBlank()) {
            url = "sqlite:ims.db";
        }
        try {
            JdbcConnection jdbc = parseJdbc(url);
            hikari.setJdbcUrl(jdbc.url());
            if (jdbc.user() != null && !jdbc.user().isBlank()) {
                hikari.setUsername(jdbc.user());
            }
            if (jdbc.password() != null && !jdbc.password().isBlank()) {
                hikari.setPassword(jdbc.password());
            }
            if (jdbc.url().startsWith("jdbc:sqlite::memory:")) {
                // 内存库需要单连接，否则不同连接看到的是彼此独立的空库。
                hikari.setMaximumPoolSize(1);
                hikari.setMinimumIdle(1);
            }
        } catch (RuntimeException e) {
            LOG.warn("数据库连接地址格式异常，已回退到本地文件库：{}", url.replaceAll("://[^@]+@", "://***@"));
            hikari.setJdbcUrl("jdbc:sqlite:ims.db");
            hikari.setMaximumPoolSize(1);
        }
        AppConfig.Dialect effective = config.detectDialectFromUrl();
        LOG.info("数据源已按配置装配，方言：{}",
                effective != null ? effective.name().toLowerCase(java.util.Locale.ROOT) : config.dialect());
        return new HikariDataSource(hikari);
    }

    /** JDBC 连接参数，密码不参与日志与字符串输出。 */
    public record JdbcConnection(String url, String user, String password) {}

    /**
     * 把配置中的连接串转换为 JDBC 地址与凭据，不回显密码。
     *
     * @param url 配置连接串
     * @return JDBC 连接参数
     */
    static JdbcConnection parseJdbc(String url) {
        String trimmed = url.trim();
        if (trimmed.equalsIgnoreCase(":memory:")) {
            return new JdbcConnection("jdbc:sqlite::memory:", null, null);
        }
        String scheme = trimmed.substring(0, Math.max(0, trimmed.indexOf(':'))).toLowerCase(java.util.Locale.ROOT);
        if (scheme.equals("sqlite") || scheme.equals("sqlite3")) {
            String path = trimmed.substring(trimmed.indexOf(':') + 1);
            while (path.startsWith("/")) {
                path = path.substring(1);
            }
            String jdbc = path.equalsIgnoreCase(":memory:") ? "jdbc:sqlite::memory:" : "jdbc:sqlite:" + path;
            return new JdbcConnection(jdbc, null, null);
        }
        URI uri = URI.create(trimmed);
        String host = uri.getHost() == null ? "127.0.0.1" : uri.getHost();
        int port = uri.getPort() > 0 ? uri.getPort() : (scheme.startsWith("mysql") || scheme.equals("mariadb") ? 3306 : 5432);
        String path = uri.getPath() == null || uri.getPath().isEmpty() ? "/ims" : uri.getPath();
        String driver = scheme.startsWith("mysql") || scheme.equals("mariadb") ? "jdbc:mysql" : "jdbc:postgresql";
        String jdbcUrl = driver + "://" + host + ":" + port + path;
        String userInfo = uri.getUserInfo();
        String user = null;
        String password = null;
        if (userInfo != null) {
            int sep = userInfo.indexOf(':');
            user = sep < 0 ? userInfo : userInfo.substring(0, sep);
            password = sep < 0 ? "" : userInfo.substring(sep + 1);
        }
        return new JdbcConnection(jdbcUrl, user, password);
    }
}
