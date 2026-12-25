package com.rabbitc.ims.server.config;

import com.moandjiezana.toml.Toml;

import java.io.File;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 应用全局运行配置：从统一配置文件读取各分组参数，再按环境变量优先级覆盖。
 *
 * <p>设计目的：为服务端装配、静态资源定位、鉴权与多语言提供唯一配置来源。
 * 配置文件缺失或格式异常时回退到本地开发默认值，不中断服务启动；
 * 环境变量覆盖仅接受可识别的取值，非法布尔值或端口保持文件原值。
 * 连接地址、签名密钥等敏感字段不参与日志输出与字符串展示。
 */
public record AppConfig(
        /** 三端监听地址、端口、装配模式与静态资源目录分组。 */
        ServerConfig server,
        /** 主数据库连接与连接池参数分组。 */
        DatabaseConfig database,
        /** 可选缓存服务连接分组。 */
        RedisConfig redis,
        /** 可选事件消息通道分组。 */
        RabbitMqConfig rabbitmq,
        /** 应用内缓存分组。 */
        CacheConfig cache,
        /** 登录签名与验证码分组。 */
        AuthConfig auth,
        /** 智能助手运行参数分组。 */
        AiConfig ai,
        /** 支付通道分组。 */
        PaymentConfig payment,
        /** 日志输出分组。 */
        LoggingConfig logging,
        /** 业务功能开关分组。 */
        FeaturesConfig features,
        /** 多语言字符串目录分组。 */
        I18nConfig i18n
) {
    /**
     * 创建包含全部配置分组的不可变实例；敏感字段由各分组的 toString 隐蔽。
     *
     * @param server   服务与静态目录分组
     * @param database 数据库连接分组
     * @param redis    缓存服务分组
     * @param rabbitmq 事件消息分组
     * @param cache    应用内缓存分组
     * @param auth     鉴权与验证码分组
     * @param ai       智能助手分组
     * @param payment  支付通道分组
     * @param logging  日志分组
     * @param features 功能开关分组
     * @param i18n     多语言分组
     */
    public AppConfig {}

    /**
     * 受支持的数据库方言枚举，仅用于判断方言与连接地址协议是否一致。
     */
    public enum Dialect {
        /** 通用关系型数据库方言一。 */
        POSTGRES,
        /** 通用关系型数据库方言二。 */
        MYSQL,
        /** 本地文件型数据库方言。 */
        SQLITE;

        /**
         * 根据名称解析方言；未知名称返回空值。
         *
         * @param name 配置中的方言名称
         * @return 对应方言，无法识别时返回 {@code null}
         */
        public static Dialect fromName(String name) {
            if (name == null) {
                return null;
            }
            return switch (name.trim().toLowerCase(Locale.ROOT)) {
                case "postgres", "postgresql" -> POSTGRES;
                case "mysql", "mariadb" -> MYSQL;
                case "sqlite", "sqlite3" -> SQLITE;
                default -> null;
            };
        }

        /**
         * 根据连接地址协议识别方言，仅分析协议名，不解析或回显凭据。
         *
         * @param url 数据库连接地址
         * @return 对应方言，无法识别时返回 {@code null}
         */
        public static Dialect fromUrl(String url) {
            if (url == null) {
                return null;
            }
            String trimmed = url.trim();
            if (trimmed.equalsIgnoreCase(":memory:")) {
                return SQLITE;
            }
            int colon = trimmed.indexOf(':');
            if (colon <= 0) {
                return null;
            }
            return fromName(trimmed.substring(0, colon));
        }

        /**
         * 判断给定连接地址的协议是否与当前方言一致。
         *
         * @param url 数据库连接地址
         * @return 一致返回 true；协议未知、地址为空或不一致返回 false
         */
        public boolean matchesUrl(String url) {
            return this == fromUrl(url);
        }
    }

    /**
     * 三端监听地址、端口、装配模式与静态资源目录。
     *
     * @param adminHost         管理端监听地址
     * @param adminPort         管理端监听端口
     * @param teacherHost       教师端监听地址
     * @param teacherPort       教师端监听端口
     * @param studentHost       学生端监听地址
     * @param studentPort       学生端监听端口
     * @param adminEnabled      是否启用管理端
     * @param teacherEnabled    是否启用教师端
     * @param studentEnabled    是否启用学生端
     * @param staticDir         管理端静态目录（相对工作目录或绝对路径）
     * @param teacherStaticDir  教师端静态目录
     * @param studentStaticDir  学生端静态目录
     * @param vueShellEnabled   是否启用可选页面模板入口
     * @param mergeMode         装配模式：单实例固定按 all 处理，配置项保留兼容
     */
    public record ServerConfig(
            /** 管理端监听地址。 */
            String adminHost,
            /** 管理端监听端口，取值 1~65535。 */
            int adminPort,
            /** 教师端监听地址。 */
            String teacherHost,
            /** 教师端监听端口，取值 1~65535。 */
            int teacherPort,
            /** 学生端监听地址。 */
            String studentHost,
            /** 学生端监听端口，取值 1~65535。 */
            int studentPort,
            /** 是否启用管理端。 */
            boolean adminEnabled,
            /** 是否启用教师端。 */
            boolean teacherEnabled,
            /** 是否启用学生端。 */
            boolean studentEnabled,
            /** 管理端前端构建产物目录。 */
            String staticDir,
            /** 教师端前端构建产物目录。 */
            String teacherStaticDir,
            /** 学生端前端构建产物目录。 */
            String studentStaticDir,
            /** 是否启用可选页面模板入口。 */
            boolean vueShellEnabled,
            /** 端口装配模式。 */
            String mergeMode
    ) {
        /**
         * 返回单实例固定的装配模式：始终为三端合并的 all。
         *
         * <p>Java 后端只有一个监听端口与一套页面，因此配置中的 merge_mode 与
         * IMS_MERGE_MODE 不再改变装配行为，统一按 all 在根页选择登录身份，
         * 并按 /admin/、/teacher/、/student/ 分区托管三套页面。
         *
         * @return 固定返回 all
         */
        public String normalizedMergeMode() {
            return "all";
        }

        /** 返回不含凭据的端口与目录摘要，供启动日志使用。 */
        @Override
        public String toString() {
            return "ServerConfig[mergeMode=" + normalizedMergeMode()
                    + ", adminPort=" + adminPort
                    + ", teacherPort=" + teacherPort
                    + ", studentPort=" + studentPort + "]";
        }
    }

    /**
     * 主数据库连接参数；连接串可能包含凭据，不参与日志与字符串输出。
     *
     * @param dialect            方言标识
     * @param url                数据库连接串（敏感）
     * @param maxConnections     连接池最大连接数
     * @param connectTimeoutSecs 连接超时秒数
     * @param sslMode            连接加密策略
     * @param mysqlTxMode        MySQL 事务模式
     * @param mysqlIndexKeyLimit MySQL 单索引键长上限（字节）
     */
    public record DatabaseConfig(
            /** 数据库方言标识。 */
            String dialect,
            /** 数据库连接串，属于敏感信息，禁止打印。 */
            String url,
            /** 连接池最大连接数。 */
            int maxConnections,
            /** 建立连接的超时秒数。 */
            long connectTimeoutSecs,
            /** 连接加密策略。 */
            String sslMode,
            /** MySQL 事务模式：strict 严格短事务或 autocommit_first 自动提交优先。 */
            String mysqlTxMode,
            /** MySQL 单索引键长上限（字节），默认 3072。 */
            int mysqlIndexKeyLimit
    ) {
        /** 返回不含连接串与凭据的方言及超时摘要。 */
        @Override
        public String toString() {
            return "DatabaseConfig[dialect=" + AppConfig.normalizedDialectName(dialect)
                    + ", maxConnections=" + maxConnections
                    + ", connectTimeoutSecs=" + connectTimeoutSecs
                    + ", mysqlTxMode=" + mysqlTxMode
                    + ", mysqlIndexKeyLimit=" + mysqlIndexKeyLimit + "]";
        }
    }

    /**
     * 可选缓存服务连接参数；连接串不参与日志输出。
     *
     * @param enabled            是否启用
     * @param url                服务地址（敏感）
     * @param keyPrefix          键名统一前缀
     * @param defaultTtlSecs     默认有效期秒数
     * @param connectTimeoutSecs 连接超时秒数
     */
    public record RedisConfig(
            /** 是否启用缓存服务。 */
            boolean enabled,
            /** 服务地址，属于敏感信息，禁止打印。 */
            String url,
            /** 缓存键统一前缀。 */
            String keyPrefix,
            /** 默认缓存有效期秒数。 */
            long defaultTtlSecs,
            /** 连接超时秒数。 */
            long connectTimeoutSecs
    ) {
        /** 返回不含连接串的启用状态摘要。 */
        @Override
        public String toString() {
            return "RedisConfig[enabled=" + enabled + ", keyPrefix=" + keyPrefix + "]";
        }
    }

    /**
     * 可选事件消息通道参数；连接串不参与日志输出。
     *
     * @param enabled            是否启用
     * @param url                通道地址（敏感）
     * @param exchange           事件交换机名称
     * @param exchangeType       交换机类型
     * @param queue              消费者队列名称
     * @param prefetch           单次预取条数
     * @param publisherConfirms  是否开启发布确认
     */
    public record RabbitMqConfig(
            /** 是否启用事件消息通道。 */
            boolean enabled,
            /** 通道地址，属于敏感信息，禁止打印。 */
            String url,
            /** 事件交换机名称。 */
            String exchange,
            /** 交换机类型。 */
            String exchangeType,
            /** 消费者队列名称。 */
            String queue,
            /** 单次预取消息条数。 */
            int prefetch,
            /** 是否开启发布确认。 */
            boolean publisherConfirms
    ) {
        /** 返回不含连接串的通道摘要。 */
        @Override
        public String toString() {
            return "RabbitMqConfig[enabled=" + enabled + ", exchange=" + exchange + ", queue=" + queue + "]";
        }
    }

    /**
     * 应用内缓存参数。
     *
     * @param enabled        是否启用业务缓存
     * @param backend        缓存后端：memory 或 redis
     * @param maxEntries     内存缓存最多条目数
     * @param defaultTtlSecs 条目默认有效期秒数
     */
    public record CacheConfig(
            /** 是否启用业务缓存。 */
            boolean enabled,
            /** 缓存后端类型。 */
            String backend,
            /** 内存缓存最多保留条目数。 */
            int maxEntries,
            /** 缓存条目默认有效期秒数。 */
            long defaultTtlSecs
    ) {}

    /**
     * 登录签名与模拟验证码参数；密钥与验证码属于敏感信息，不参与日志输出。
     *
     * @param secret         令牌签名密钥（敏感）
     * @param tokenTtlHours  登录令牌有效期小时数
     * @param mockVerify     是否启用本地模拟验证码校验
     * @param mockCode       模拟验证码（敏感）
     */
    public record AuthConfig(
            /** 令牌签名密钥，属于敏感信息，禁止打印。 */
            String secret,
            /** 登录令牌有效期小时数。 */
            long tokenTtlHours,
            /** 是否启用本地模拟验证码校验。 */
            boolean mockVerify,
            /** 模拟验证码，属于敏感信息，禁止打印。 */
            String mockCode
    ) {
        /** 返回不含密钥与验证码的鉴权摘要。 */
        @Override
        public String toString() {
            return "AuthConfig[tokenTtlHours=" + tokenTtlHours + ", mockVerify=" + mockVerify + "]";
        }
    }

    /**
     * 智能助手运行参数。
     *
     * @param available        是否启用智能助手能力
     * @param maxToolRounds    单次对话最大连续工具轮数
     * @param contextMessages  发送给模型的近期历史消息条数
     */
    public record AiConfig(
            /** 是否启用智能助手能力。 */
            boolean available,
            /** 单次对话允许的最大连续工具轮数。 */
            int maxToolRounds,
            /** 近期历史消息条数上限。 */
            int contextMessages
    ) {}

    /**
     * 支付通道参数。
     *
     * @param mode         支付模式：MOCK、WECHAT 或 ALIPAY
     * @param mockBaseUrl  模拟支付服务地址，可为空
     */
    public record PaymentConfig(
            /** 支付模式。 */
            String mode,
            /** 模拟支付服务基础地址，留空使用内置实现。 */
            String mockBaseUrl
    ) {}

    /**
     * 日志输出参数。
     *
     * @param level          日志级别
     * @param file           日志文件路径
     * @param retentionDays  日志文件保留天数，0 表示长期保留
     * @param maxSizeMb      单个日志文件大小上限（兆字节）
     */
    public record LoggingConfig(
            /** 日志级别。 */
            String level,
            /** 日志文件路径。 */
            String file,
            /** 日志保留天数，0 表示长期保留。 */
            long retentionDays,
            /** 单文件大小上限（兆字节）。 */
            long maxSizeMb
    ) {}

    /**
     * 业务功能开关。
     *
     * @param mockEmail    是否使用本地模拟邮件发送
     * @param smsEnabled   是否启用短信通知
     * @param shadowDiff   是否启用新旧实现双跑结果比对
     * @param auditEnabled 是否启用操作审计记录
     */
    public record FeaturesConfig(
            /** 是否使用本地模拟邮件发送。 */
            boolean mockEmail,
            /** 是否启用短信通知。 */
            boolean smsEnabled,
            /** 是否启用新旧实现双跑比对。 */
            boolean shadowDiff,
            /** 是否启用操作审计记录。 */
            boolean auditEnabled
    ) {}

    /**
     * 多语言字符串目录参数；语言标识与目录供页面文案加载使用。
     *
     * @param enabled        是否启用多语言框架
     * @param defaultLocale  默认语言标识
     * @param fallback       兜底语言标识
     * @param dir            语言包所在目录
     * @param browserPersist 是否允许浏览器持久化语言选择
     */
    public record I18nConfig(
            /** 是否启用多语言框架。 */
            boolean enabled,
            /** 默认语言标识，对应语言包文件名。 */
            String defaultLocale,
            /** 兜底语言标识。 */
            String fallback,
            /** 语言包所在目录，相对工作目录或绝对路径。 */
            String dir,
            /** 是否允许浏览器持久化保存语言选择。 */
            boolean browserPersist
    ) {}

    /**
     * 创建全部分组均为本地开发默认值的配置实例。
     *
     * @return 默认配置
     */
    public static AppConfig defaults() {
        return new AppConfig(
                new ServerConfig("127.0.0.1", 8080, "127.0.0.1", 8081, "127.0.0.1", 8082,
                        true, true, true, "web/dist", "web/teacher/dist", "web/student/dist",
                        false, "all"),
                new DatabaseConfig("postgres", "postgres://postgres:123456@127.0.0.1:5432/ims_rust",
                        10, 10, "prefer", "strict", 3072),
                new RedisConfig(false, "redis://127.0.0.1:6379/0", "ims:", 300, 3),
                new RabbitMqConfig(false, "amqp://guest:guest@127.0.0.1:5672/%2f",
                        "ims.events", "topic", "ims.events.worker", 16, true),
                new CacheConfig(true, "memory", 2048, 300),
                new AuthConfig("dev-local-change-me-before-production", 24, true, "123456"),
                new AiConfig(true, 8, 10),
                new PaymentConfig("MOCK", ""),
                new LoggingConfig("info", "logs/ims.log", 30, 20),
                new FeaturesConfig(true, false, false, true),
                new I18nConfig(true, "zh_cn", "zh_cn", "i18n", true)
        );
    }

    /**
     * 按指定路径与环境变量读取配置：先取文件值（缺失回退默认值），再应用环境变量覆盖。
     *
     * @param path 配置文件路径，允许为 null（按默认路径处理）
     * @param env  环境变量映射，允许为 null（不覆盖）
     * @return 加载完成的配置实例
     */
    public static AppConfig load(Path path, Map<String, String> env) {
        // ---- 段落：读取配置文件并合并默认值 ----
        AppConfig base = defaults();
        if (path != null) {
            File file = path.toFile();
            if (file.isFile()) {
                try {
                    Map<String, Object> root = new Toml().read(file).to(LinkedHashMap.class);
                    if (root != null) {
                        base = fromMap(root);
                    }
                } catch (RuntimeException ex) {
                    // 配置文件损坏时保持默认值，避免阻断启动；仅记录非敏感摘要。
                    AppConfigLoader.logWarning("配置文件格式异常，已使用本地默认值：" + ex.getClass().getSimpleName());
                }
            } else {
                AppConfigLoader.logInfo("未找到配置文件，已使用本地默认值：" + path);
            }
        }
        // ---- 段落：环境变量优先级覆盖 ----
        return base.applyEnv(env == null ? Map.of() : env);
    }

    /**
     * 返回规范化的方言名称，用于装配决策；无法识别时返回原值。
     *
     * @return 小写方言标识
     */
    public String dialect() {
        return normalizedDialectName(database.dialect());
    }

    /**
     * 返回主数据库连接串，供数据访问层建立连接使用；调用方不得将其写入日志。
     *
     * @return 数据库连接串
     */
    public String databaseUrl() {
        return database.url();
    }

    /**
     * 仅从连接地址协议推断方言，不读取凭据。
     *
     * @return 推断出的方言，协议无法识别时返回 {@code null}
     */
    public Dialect detectDialectFromUrl() {
        return Dialect.fromUrl(database.url());
    }

    /**
     * 判断配置的方言与连接地址协议是否一致。
     *
     * @return 两者一致返回 true；否则返回 false
     */
    public boolean isDialectUrlConsistent() {
        Dialect configured = Dialect.fromName(database.dialect());
        return configured != null && configured.matchesUrl(database.url());
    }

    /**
     * 返回单实例固定的装配模式：始终为 all。
     *
     * @return 装配模式
     */
    public String normalizedMergeMode() {
        return server.normalizedMergeMode();
    }

    /**
     * 返回不含任何密钥、验证码或连接串的配置摘要，供启动日志与诊断使用。
     *
     * @return 非敏感字段列表
     */
    public List<String> safeSummary() {
        List<String> lines = new ArrayList<>();
        lines.add("装配模式=" + normalizedMergeMode());
        lines.add("管理端端口=" + server.adminPort() + "，教师端端口=" + server.teacherPort()
                + "，学生端端口=" + server.studentPort());
        lines.add("静态目录=" + server.staticDir() + "，" + server.teacherStaticDir()
                + "，" + server.studentStaticDir());
        Dialect effective = detectDialectFromUrl();
        lines.add("数据库方言=" + (effective != null ? effective.name().toLowerCase(Locale.ROOT) : dialect())
                + "，协议一致=" + isDialectUrlConsistent());
        lines.add("多语言=" + (i18n.enabled() ? "开启" : "关闭")
                + "，默认语言=" + i18n.defaultLocale() + "，目录=" + i18n.dir());
        lines.add("日志级别=" + logging.level());
        return Collections.unmodifiableList(lines);
    }

    /** 返回不含敏感信息的配置摘要字符串。 */
    @Override
    public String toString() {
        return "AppConfig" + safeSummary();
    }

    /**
     * 应用环境变量覆盖；未设置或取值非法的变量保持文件原值。
     *
     * @param env 环境变量映射
     * @return 覆盖后的新配置实例
     */
    public AppConfig applyEnv(Map<String, String> env) {
        // ---- 段落：服务地址、端口与装配模式 ----
        String adminHost = envString(env, "IMS_HOST").orElse(server.adminHost());
        int adminPort = envPort(env, "IMS_PORT").orElse(server.adminPort());
        int teacherPort = envPort(env, "IMS_TEACHER_PORT").orElse(server.teacherPort());
        int studentPort = envPort(env, "IMS_STUDENT_PORT").orElse(server.studentPort());
        // 单实例固定三端合并装配，IMS_MERGE_MODE 仅保留兼容读取，不改变运行模式。
        ServerConfig newServer = new ServerConfig(
                adminHost, adminPort,
                server.teacherHost(), teacherPort,
                server.studentHost(), studentPort,
                server.adminEnabled(), server.teacherEnabled(), server.studentEnabled(),
                server.staticDir(), server.teacherStaticDir(), server.studentStaticDir(),
                server.vueShellEnabled(), server.mergeMode()
        );
        // ---- 段落：数据库、鉴权与功能开关 ----
        DatabaseConfig newDatabase = new DatabaseConfig(
                database.dialect(),
                envString(env, "DATABASE_URL").orElse(database.url()),
                database.maxConnections(), database.connectTimeoutSecs(), database.sslMode(),
                envString(env, "IMS_MYSQL_TX_MODE").orElse(database.mysqlTxMode()),
                database.mysqlIndexKeyLimit()
        );
        AuthConfig newAuth = new AuthConfig(
                envString(env, "IMS_SECRET").orElse(auth.secret()),
                auth.tokenTtlHours(),
                envBool(env, "IMS_MOCK_VERIFY").orElse(auth.mockVerify()),
                envString(env, "IMS_MOCK_CODE").orElse(auth.mockCode())
        );
        AiConfig newAi = new AiConfig(
                envBool(env, "IMS_AI_AVAILABLE").orElse(ai.available()),
                ai.maxToolRounds(), ai.contextMessages()
        );
        // ---- 段落：可选基础设施、日志与多语言 ----
        RedisConfig newRedis = new RedisConfig(
                envBool(env, "IMS_REDIS_ENABLED").orElse(redis.enabled()),
                envString(env, "IMS_REDIS_URL").orElse(redis.url()),
                redis.keyPrefix(), redis.defaultTtlSecs(), redis.connectTimeoutSecs()
        );
        RabbitMqConfig newRabbitMq = new RabbitMqConfig(
                envBool(env, "IMS_RABBITMQ_ENABLED").orElse(rabbitmq.enabled()),
                envString(env, "IMS_RABBITMQ_URL").orElse(rabbitmq.url()),
                rabbitmq.exchange(), rabbitmq.exchangeType(), rabbitmq.queue(),
                rabbitmq.prefetch(), rabbitmq.publisherConfirms()
        );
        LoggingConfig newLogging = new LoggingConfig(
                logging.level(),
                envString(env, "IMS_LOG_FILE").orElse(logging.file()),
                logging.retentionDays(), logging.maxSizeMb()
        );
        I18nConfig newI18n = new I18nConfig(
                i18n.enabled(),
                envString(env, "IMS_LOCALE").orElse(i18n.defaultLocale()),
                i18n.fallback(),
                envString(env, "IMS_I18N_DIR").orElse(i18n.dir()),
                i18n.browserPersist()
        );
        return new AppConfig(newServer, newDatabase, newRedis, newRabbitMq, cache,
                newAuth, newAi, payment, newLogging, features, newI18n);
    }

    /**
     * 将解析后的配置表逐段合并到默认配置，缺失字段沿用默认值。
     *
     * @param root TOML 根表
     * @return 合并后的配置
     */
    private static AppConfig fromMap(Map<String, Object> root) {
        // ---- 段落：逐组解析 ----
        Map<String, Object> s = table(root, "server");
        Map<String, Object> d = table(root, "database");
        Map<String, Object> r = table(root, "redis");
        Map<String, Object> m = table(root, "rabbitmq");
        Map<String, Object> c = table(root, "cache");
        Map<String, Object> a = table(root, "auth");
        Map<String, Object> ai = table(root, "ai");
        Map<String, Object> p = table(root, "payment");
        Map<String, Object> l = table(root, "logging");
        Map<String, Object> f = table(root, "features");
        Map<String, Object> i = table(root, "i18n");

        AppConfig defaults = defaults();
        ServerConfig ds = defaults.server();
        DatabaseConfig dd = defaults.database();
        RedisConfig dr = defaults.redis();
        RabbitMqConfig dm = defaults.rabbitmq();
        CacheConfig dc = defaults.cache();
        AuthConfig da = defaults.auth();
        AiConfig dai = defaults.ai();
        PaymentConfig dp = defaults.payment();
        LoggingConfig dl = defaults.logging();
        FeaturesConfig df = defaults.features();
        I18nConfig di = defaults.i18n();

        // ---- 段落：构造各分组 ----
        ServerConfig serverCfg = new ServerConfig(
                str(s, "admin_host", ds.adminHost()),
                port(s, "admin_port", ds.adminPort()),
                str(s, "teacher_host", ds.teacherHost()),
                port(s, "teacher_port", ds.teacherPort()),
                str(s, "student_host", ds.studentHost()),
                port(s, "student_port", ds.studentPort()),
                bool(s, "admin_enabled", ds.adminEnabled()),
                bool(s, "teacher_enabled", ds.teacherEnabled()),
                bool(s, "student_enabled", ds.studentEnabled()),
                str(s, "static_dir", ds.staticDir()),
                str(s, "teacher_static_dir", ds.teacherStaticDir()),
                str(s, "student_static_dir", ds.studentStaticDir()),
                bool(s, "vue_shell_enabled", ds.vueShellEnabled()),
                str(s, "merge_mode", ds.mergeMode())
        );
        DatabaseConfig databaseCfg = new DatabaseConfig(
                str(d, "dialect", dd.dialect()),
                str(d, "url", dd.url()),
                integer(d, "max_connections", dd.maxConnections()),
                longValue(d, "connect_timeout_secs", dd.connectTimeoutSecs()),
                str(d, "ssl_mode", dd.sslMode()),
                str(d, "mysql_tx_mode", dd.mysqlTxMode()),
                integer(d, "mysql_index_key_limit", dd.mysqlIndexKeyLimit())
        );
        RedisConfig redisCfg = new RedisConfig(
                bool(r, "enabled", dr.enabled()),
                str(r, "url", dr.url()),
                str(r, "key_prefix", dr.keyPrefix()),
                longValue(r, "default_ttl_secs", dr.defaultTtlSecs()),
                longValue(r, "connect_timeout_secs", dr.connectTimeoutSecs())
        );
        RabbitMqConfig rabbitCfg = new RabbitMqConfig(
                bool(m, "enabled", dm.enabled()),
                str(m, "url", dm.url()),
                str(m, "exchange", dm.exchange()),
                str(m, "exchange_type", dm.exchangeType()),
                str(m, "queue", dm.queue()),
                integer(m, "prefetch", dm.prefetch()),
                bool(m, "publisher_confirms", dm.publisherConfirms())
        );
        CacheConfig cacheCfg = new CacheConfig(
                bool(c, "enabled", dc.enabled()),
                str(c, "backend", dc.backend()),
                integer(c, "max_entries", dc.maxEntries()),
                longValue(c, "default_ttl_secs", dc.defaultTtlSecs())
        );
        AuthConfig authCfg = new AuthConfig(
                str(a, "secret", da.secret()),
                longValue(a, "token_ttl_hours", da.tokenTtlHours()),
                bool(a, "mock_verify", da.mockVerify()),
                str(a, "mock_code", da.mockCode())
        );
        AiConfig aiCfg = new AiConfig(
                bool(ai, "available", dai.available()),
                integer(ai, "max_tool_rounds", dai.maxToolRounds()),
                integer(ai, "context_messages", dai.contextMessages())
        );
        PaymentConfig paymentCfg = new PaymentConfig(
                str(p, "mode", dp.mode()),
                str(p, "mock_base_url", dp.mockBaseUrl())
        );
        LoggingConfig loggingCfg = new LoggingConfig(
                str(l, "level", dl.level()),
                str(l, "file", dl.file()),
                longValue(l, "retention_days", dl.retentionDays()),
                longValue(l, "max_size_mb", dl.maxSizeMb())
        );
        FeaturesConfig featuresCfg = new FeaturesConfig(
                bool(f, "mock_email", df.mockEmail()),
                bool(f, "sms_enabled", df.smsEnabled()),
                bool(f, "shadow_diff", df.shadowDiff()),
                bool(f, "audit_enabled", df.auditEnabled())
        );
        I18nConfig i18nCfg = new I18nConfig(
                bool(i, "enabled", di.enabled()),
                str(i, "default_locale", di.defaultLocale()),
                str(i, "fallback", di.fallback()),
                str(i, "dir", di.dir()),
                bool(i, "browser_persist", di.browserPersist())
        );
        return new AppConfig(serverCfg, databaseCfg, redisCfg, rabbitCfg, cacheCfg,
                authCfg, aiCfg, paymentCfg, loggingCfg, featuresCfg, i18nCfg);
    }

    /** 规范化方言名称，未知值原样返回。 */
    private static String normalizedDialectName(String value) {
        Dialect dialect = Dialect.fromName(value);
        if (dialect == null) {
            return value == null ? "" : value;
        }
        return dialect.name().toLowerCase(Locale.ROOT);
    }

    /** 安全读取子表；键缺失或类型不符时返回空表。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> table(Map<String, Object> root, String key) {
        Object value = root.get(key);
        return value instanceof Map<?, ?> map ? (Map<String, Object>) map : Map.of();
    }

    /** 读取字符串值；空白文本视作缺失。 */
    private static String str(Map<String, Object> table, String key, String fallback) {
        Object value = table.get(key);
        if (value instanceof String text && !text.isBlank()) {
            return text;
        }
        return fallback;
    }

    /** 读取布尔值；类型不符时保持默认。 */
    private static boolean bool(Map<String, Object> table, String key, boolean fallback) {
        Object value = table.get(key);
        return value instanceof Boolean flag ? flag : fallback;
    }

    /** 读取整数值；仅接受 1~65535 端口范围。 */
    private static int port(Map<String, Object> table, String key, int fallback) {
        int parsed = integer(table, key, fallback);
        return parsed >= 1 && parsed <= 65535 ? parsed : fallback;
    }

    /** 读取整数值；类型不符时保持默认。 */
    private static int integer(Map<String, Object> table, String key, int fallback) {
        Object value = table.get(key);
        if (value instanceof Number number) {
            long raw = number.longValue();
            if (raw >= Integer.MIN_VALUE && raw <= Integer.MAX_VALUE) {
                return (int) raw;
            }
        }
        return fallback;
    }

    /** 读取长整数值；类型不符时保持默认。 */
    private static long longValue(Map<String, Object> table, String key, long fallback) {
        Object value = table.get(key);
        return value instanceof Number number ? number.longValue() : fallback;
    }

    /** 读取非空字符串型环境变量。 */
    private static java.util.Optional<String> envString(Map<String, String> env, String key) {
        String value = env.get(key);
        return value == null || value.isBlank()
                ? java.util.Optional.empty()
                : java.util.Optional.of(value.trim());
    }

    /** 读取布尔型环境变量，兼容 1/0、true/false、yes/no、on/off。 */
    private static java.util.Optional<Boolean> envBool(Map<String, String> env, String key) {
        return envString(env, key).map(value -> switch (value.toLowerCase(Locale.ROOT)) {
            case "1", "true", "yes", "on" -> true;
            case "0", "false", "no", "off" -> false;
            default -> null;
        });
    }

    /** 读取端口型环境变量；非数字或越界时返回空值。 */
    private static java.util.OptionalInt envPort(Map<String, String> env, String key) {
        java.util.Optional<String> text = envString(env, key);
        if (text.isEmpty()) {
            return java.util.OptionalInt.empty();
        }
        try {
            int value = Integer.parseInt(text.get());
            return value >= 1 && value <= 65535
                    ? java.util.OptionalInt.of(value)
                    : java.util.OptionalInt.empty();
        } catch (NumberFormatException ex) {
            return java.util.OptionalInt.empty();
        }
    }
}
