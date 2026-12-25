package com.rabbitc.ims.server.config;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一配置加载入口：确定配置文件路径、读取分组参数、应用环境变量覆盖并记录安全启动摘要。
 *
 * <p>路径优先级为 {@code IMS_CONFIG} 环境变量、工作目录下 {@code config.toml}；
 * 文件缺失或格式异常时回退本地默认值，不阻断启动。
 * 启动日志只输出非敏感摘要，绝不打印签名密钥、验证码、连接串或数据库密码。
 */
@Configuration
public class AppConfigLoader {

    /** 默认配置文件名，相对工作目录解析。 */
    public static final String DEFAULT_CONFIG_FILE = "config.toml";

    /** 内部日志器，仅输出脱敏后的装配信息。 */
    private static final Logger LOG = LoggerFactory.getLogger(AppConfigLoader.class);

    /** 创建配置加载装配对象。 */
    public AppConfigLoader() {}

    /**
     * 向装配容器提供唯一的全局配置实例。
     *
     * @return 已完成读取与环境变量覆盖的配置
     */
    @Bean
    public AppConfig appConfig() {
        return load();
    }

    /**
     * 按当前进程环境变量加载配置。
     *
     * @return 加载完成的配置实例
     */
    public static AppConfig load() {
        // ---- 段落：环境变量优先，系统属性可作为等价覆盖入口 ----
        Map<String, String> env = new LinkedHashMap<>(System.getenv());
        for (String name : System.getProperties().stringPropertyNames()) {
            String value = System.getProperty(name);
            if (value != null) {
                env.put(name, value);
            }
        }
        return load(configPath(env), env);
    }

    /**
     * 按显式路径与环境变量映射加载配置，便于测试与多实例装配。
     *
     * @param path 配置文件路径，允许为 null
     * @param env  环境变量映射，允许为 null
     * @return 加载完成的配置实例
     */
    public static AppConfig load(Path path, Map<String, String> env) {
        // ---- 段落：确定路径并读取 ----
        Path effective = path != null ? path : configPath(env);
        AppConfig config = AppConfig.load(effective, env);
        // ---- 段落：输出非敏感启动摘要 ----
        LOG.info("配置加载完成：{}", effective);
        for (String line : config.safeSummary()) {
            LOG.info("配置摘要：{}", line);
        }
        if (!config.isDialectUrlConsistent()) {
            LOG.warn("配置提示：数据库方言与连接地址协议不一致，将按连接地址协议装配");
        }
        // ---- 段落：MySQL 专属配置提示，非法值由策略回退到默认值 ----
        String txMode = config.database().mysqlTxMode();
        if (txMode != null && !txMode.isBlank()
                && !"strict".equalsIgnoreCase(txMode.trim())
                && !"autocommit_first".equalsIgnoreCase(txMode.trim())) {
            LOG.warn("配置提示：MySQL 事务模式不支持「{}」，已回退到 strict", txMode);
        }
        int keyLimit = config.database().mysqlIndexKeyLimit();
        if (keyLimit < 256 || keyLimit > com.rabbitc.ims.db.dialect.MySqlPolicy.MYSQL_MAX_INDEX_KEY_BYTES) {
            LOG.warn("配置提示：MySQL 索引键长上限超出 256 到 3072 字节，已回退到 3072 字节");
        }
        return config;
    }

    /**
     * 解析配置文件路径：优先读取 {@code IMS_CONFIG}，否则使用工作目录下 {@code config.toml}。
     *
     * @param env 环境变量映射，允许为 null
     * @return 配置文件路径
     */
    public static Path configPath(Map<String, String> env) {
        if (env != null) {
            String explicit = env.get("IMS_CONFIG");
            if (explicit != null && !explicit.isBlank()) {
                return Path.of(explicit.trim());
            }
        }
        return Path.of(DEFAULT_CONFIG_FILE);
    }

    /** 记录不含凭据的启动提示，供配置解析过程复用。 */
    static void logInfo(String message) {
        LOG.info("{}", message);
    }

    /** 记录不含凭据的启动警告，供配置解析过程复用。 */
    static void logWarning(String message) {
        LOG.warn("{}", message);
    }
}
