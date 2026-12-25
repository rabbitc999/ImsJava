package com.rabbitc.ims.server.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/**
 * 配置加载、环境变量覆盖与敏感信息保护测试。
 */
class AppConfigLoaderTest {

    /** 临时目录，用于隔离配置文件与静态资源。 */
    @TempDir
    Path tempDir;

    /** 验证配置文件缺失时回退默认值且单实例固定三端合并装配。 */
    @Test
    void missingFileUsesDefaults() {
        AppConfig config = AppConfigLoader.load(tempDir.resolve("absent.toml"), Map.of());
        assertEquals(8080, config.server().adminPort());
        assertEquals("zh_cn", config.i18n().defaultLocale());
        assertEquals("all", config.normalizedMergeMode());
        assertTrue(config.isDialectUrlConsistent());
    }

    /** 验证单实例强制 all：配置文件与环境变量写 separated 或 portal 均不改变运行模式。 */
    @Test
    void singleInstanceForcesAllMode() throws Exception {
        Path file = tempDir.resolve("config.toml");
        Files.writeString(file, """
                [server]
                merge_mode = "separated"
                """, StandardCharsets.UTF_8);
        assertEquals("all", AppConfigLoader.load(file, Map.of()).normalizedMergeMode());
        assertEquals("all", AppConfigLoader.load(file, Map.of("IMS_MERGE_MODE", "separated"))
                .normalizedMergeMode());
        assertEquals("all", AppConfigLoader.load(file, Map.of("IMS_MERGE_MODE", "portal"))
                .normalizedMergeMode());
    }

    /** 验证按分组读取配置文件并保留中文注释文件语义。 */
    @Test
    void readsGroupedTomlValues() throws Exception {
        Path file = tempDir.resolve("config.toml");
        Files.writeString(file, """
                # 中文注释不应影响解析
                [server]
                admin_port = 9080
                merge_mode = "all"
                static_dir = "web/dist"
                [database]
                dialect = "sqlite"
                url = "sqlite://local.db"
                [i18n]
                default_locale = "en_us"
                dir = "i18n"
                """, StandardCharsets.UTF_8);
        AppConfig config = AppConfigLoader.load(file, Map.of());
        assertEquals(9080, config.server().adminPort());
        assertEquals("all", config.normalizedMergeMode());
        assertEquals("sqlite", config.dialect());
        assertEquals("sqlite://local.db", config.databaseUrl());
        assertTrue(config.isDialectUrlConsistent());
        assertEquals("en_us", config.i18n().defaultLocale());
        assertEquals("i18n", config.i18n().dir());
    }

    /** 验证环境变量优先覆盖文件值，且非法取值保持文件原值。 */
    @Test
    void envOverridesTakePrecedence() throws Exception {
        Path file = tempDir.resolve("config.toml");
        Files.writeString(file, """
                [server]
                admin_port = 8080
                merge_mode = "separated"
                [database]
                dialect = "postgres"
                url = "postgres://local/db"
                [i18n]
                default_locale = "zh_cn"
                dir = "i18n"
                """, StandardCharsets.UTF_8);
        Map<String, String> env = Map.ofEntries(
                Map.entry("IMS_PORT", "18080"),
                Map.entry("IMS_MERGE_MODE", "all"),
                Map.entry("DATABASE_URL", "mysql://local/ims_env"),
                Map.entry("IMS_LOCALE", "en_us"),
                Map.entry("IMS_I18N_DIR", "custom/i18n"),
                Map.entry("IMS_AI_AVAILABLE", "off"),
                Map.entry("IMS_MOCK_VERIFY", "0"),
                Map.entry("IMS_SECRET", "env-only-secret-value"),
                Map.entry("IMS_LOG_FILE", "logs/custom.log")
        );
        AppConfig config = AppConfigLoader.load(file, env);
        assertEquals(18080, config.server().adminPort());
        assertEquals("all", config.normalizedMergeMode());
        assertEquals("mysql://local/ims_env", config.databaseUrl());
        assertEquals("en_us", config.i18n().defaultLocale());
        assertEquals("custom/i18n", config.i18n().dir());
        assertFalse(config.ai().available());
        assertFalse(config.auth().mockVerify());
        assertEquals("env-only-secret-value", config.auth().secret());
        assertEquals("logs/custom.log", config.logging().file());
        assertFalse(config.isDialectUrlConsistent());

        AppConfig invalidEnv = AppConfigLoader.load(file, Map.of("IMS_PORT", "not-a-port"));
        assertEquals(8080, invalidEnv.server().adminPort());
    }

    /** 验证 IMS_CONFIG 指定路径优先于默认路径。 */
    @Test
    void imsConfigSelectsPath() {
        Path custom = tempDir.resolve("custom.toml");
        assertEquals(custom, AppConfigLoader.configPath(Map.of("IMS_CONFIG", custom.toString())));
        assertEquals(Path.of("config.toml"), AppConfigLoader.configPath(Map.of()));
    }

    /** 验证方言与连接协议一致性判断及协议识别不回显凭据。 */
    @Test
    void dialectUrlConsistency() {
        assertEquals(AppConfig.Dialect.POSTGRES, AppConfig.Dialect.fromUrl("postgresql://u:p@h/db"));
        assertEquals(AppConfig.Dialect.MYSQL, AppConfig.Dialect.fromUrl("mariadb://u:p@h/db"));
        assertEquals(AppConfig.Dialect.SQLITE, AppConfig.Dialect.fromUrl(":memory:"));
        assertNull(AppConfig.Dialect.fromUrl("oracle://u:p@h/db"));
        assertTrue(AppConfig.Dialect.POSTGRES.matchesUrl("postgres://u:p@h/db"));
        assertFalse(AppConfig.Dialect.POSTGRES.matchesUrl("mysql://u:p@h/db"));
    }

    /** 验证启动摘要与 toString 不泄露密钥、验证码或数据库凭据。 */
    @Test
    void safeSummaryNeverLeaksSecrets() {
        String secret = "super-secret-token-value";
        String password = "db-secret-password";
        AppConfig config = AppConfigLoader.load(tempDir.resolve("missing.toml"),
                Map.of("IMS_SECRET", secret,
                        "DATABASE_URL", "postgres://postgres:" + password + "@127.0.0.1:5432/ims"));
        String summary = String.join("\n", config.safeSummary()) + "\n" + config;
        assertFalse(summary.contains(secret));
        assertFalse(summary.contains(password));
        assertFalse(summary.contains("postgres://"));
    }

    /** 验证复制到工程根目录的配置文件可正常解析，且不读取种子配置。 */
    @Test
    void projectConfigFileLoads() {
        Path file = Files.isRegularFile(Path.of("config.toml"))
                ? Path.of("config.toml") : Path.of("../config.toml");
        assertTrue(Files.isRegularFile(file));
        AppConfig config = AppConfigLoader.load(file, Map.of());
        assertEquals("all", config.normalizedMergeMode());
        assertEquals("postgres", config.dialect());
        assertEquals("zh_cn", config.i18n().defaultLocale());
        assertTrue(config.ai().available());
        assertTrue(config.isDialectUrlConsistent());
    }
}
