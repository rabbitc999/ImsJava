package com.rabbitc.ims.db;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.RustType;
import com.rabbitc.ims.db.dialect.MySqlPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * MySQL 专属兼容策略的单元测试，验证结构白名单、索引键长预算与事务模式解析。
 */
class MySqlPolicyTest {

    /** 每个用例后恢复默认限制与事务模式，避免影响其他测试。 */
    @AfterEach
    void restoreDefaults() {
        MySqlPolicy.setIndexKeyLimit(MySqlPolicy.MYSQL_MAX_INDEX_KEY_BYTES);
        MySqlPolicy.setTxMode("strict");
    }

    /** 验证禁用结构均被白名单拦截且提示不泄露实现细节。 */
    @Test
    void rejectsForbiddenSchemaFeatures() {
        String[] statements = {
            "ALTER TABLE `t` ADD CONSTRAINT `fk` FOREIGN KEY (`a`) REFERENCES `p` (`id`)",
            "ALTER TABLE `t` ADD CONSTRAINT `fk` FOREIGN KEY (`a`) REFERENCES `p` (`id`) ON DELETE CASCADE",
            "CREATE TABLE `t` (`status` ENUM('A', 'B'))",
            "CREATE TRIGGER `tr` AFTER INSERT ON `t` FOR EACH ROW INSERT INTO `log` (`id`) VALUES ('x')"
        };
        for (String sql : statements) {
            ApiError err = assertThrows(ApiError.class, () -> MySqlPolicy.checkSql(sql, null), sql);
            assertEquals("当前数据库结构不受支持，请联系管理员", err.getMessage());
        }
    }

    /** 验证合规语句及反引号标识符中的关键字不会误拦截。 */
    @Test
    void allowsCompliantStatementsAndQuotedIdentifiers() {
        assertDoesNotThrow(() -> MySqlPolicy.checkSql(
            "CREATE TABLE IF NOT EXISTS `t` (`id` VARCHAR(255) PRIMARY KEY, `status` VARCHAR(255))", null));
        assertDoesNotThrow(() -> MySqlPolicy.checkSql("CREATE UNIQUE INDEX `uq_code` ON `t` (`code`)", null));
        assertDoesNotThrow(() -> MySqlPolicy.checkSql(
            "SELECT `t_`.`id` FROM `t` AS `t_` WHERE `t_`.`status` = 'FOREIGN KEY ENUM('", null));
        assertDoesNotThrow(() -> MySqlPolicy.checkSql(
            "CREATE TABLE `foreign_key_enum` (`id` VARCHAR(255) PRIMARY KEY)", null));
    }

    /** 验证联合索引按实际字节预算判定：数值列允许，文本列超限拦截。 */
    @Test
    void compositeIndexUsesKeyLengthBudget() {
        String small = "CREATE TABLE `t` (`id` VARCHAR(255) PRIMARY KEY, `a` BIGINT, `b` INT, KEY `ix_ab` (`a`, `b`))";
        assertDoesNotThrow(() -> MySqlPolicy.checkSql(small, null));
        String twoText = "CREATE TABLE `t` (`id` VARCHAR(255) PRIMARY KEY, `a` VARCHAR(255), `b` VARCHAR(255), KEY `ix_ab` (`a`, `b`))";
        assertDoesNotThrow(() -> MySqlPolicy.checkSql(twoText, null));
        String tooLong = "CREATE TABLE `t` (`id` VARCHAR(255) PRIMARY KEY, `a` VARCHAR(255), `b` VARCHAR(255), `c` VARCHAR(255), KEY `ix_abc` (`a`, `b`, `c`))";
        assertThrows(ApiError.class, () -> MySqlPolicy.checkSql(tooLong, null));
        assertDoesNotThrow(() -> MySqlPolicy.checkSql("CREATE UNIQUE INDEX `uq` ON `t` (`a`, `b`)", 2040));
        assertThrows(ApiError.class, () -> MySqlPolicy.checkSql("CREATE UNIQUE INDEX `uq` ON `t` (`a`, `b`)", 4080));
    }

    /** 验证实例键长上限可按配置收紧。 */
    @Test
    void indexKeyLimitIsConfigurable() {
        MySqlPolicy.setIndexKeyLimit(1536);
        assertEquals(1536, MySqlPolicy.indexKeyLimit());
        String sql = "CREATE TABLE `t` (`id` VARCHAR(255) PRIMARY KEY, `code` VARCHAR(255), UNIQUE KEY `uq` (`code`))";
        assertThrows(ApiError.class, () -> MySqlPolicy.checkSql(sql, null));
        MySqlPolicy.setIndexKeyLimit(99999);
        assertEquals(MySqlPolicy.MYSQL_MAX_INDEX_KEY_BYTES, MySqlPolicy.indexKeyLimit());
        assertDoesNotThrow(() -> MySqlPolicy.checkSql(sql, null));
    }

    /** 验证基于元数据的列字节数与二级索引隐式主键叠加口径。 */
    @Test
    void columnAndIndexBytesFromMeta() {
        assertEquals(1020, MySqlPolicy.columnKeyBytes(RustType.STR));
        assertEquals(1020, MySqlPolicy.columnKeyBytes(RustType.ENUM));
        assertEquals(4, MySqlPolicy.columnKeyBytes(RustType.INT));
        assertEquals(8, MySqlPolicy.columnKeyBytes(RustType.LONG));
        assertEquals(1, MySqlPolicy.columnKeyBytes(RustType.BOOL));
        assertEquals(0, MySqlPolicy.columnKeyBytes(RustType.BYTES));
        assertEquals(2040, MySqlPolicy.indexBytes(new int[]{1020}, 1020));
        assertEquals(1020, MySqlPolicy.indexBytes(new int[]{1020}, 0));
    }

    /** 验证事务模式默认严格短事务及配置解析。 */
    @Test
    void txModeDefaultsToStrictAndParses() {
        assertEquals(MySqlPolicy.TxMode.STRICT, MySqlPolicy.txMode());
        assertEquals(MySqlPolicy.TxMode.STRICT, MySqlPolicy.TxMode.fromName("strict"));
        assertEquals(MySqlPolicy.TxMode.AUTOCOMMIT_FIRST, MySqlPolicy.TxMode.fromName(" AUTOCOMMIT_FIRST "));
        assertEquals(MySqlPolicy.TxMode.STRICT, MySqlPolicy.TxMode.fromName("unknown"));
        MySqlPolicy.setTxMode("autocommit_first");
        assertEquals(MySqlPolicy.TxMode.AUTOCOMMIT_FIRST, MySqlPolicy.txMode());
        assertTrue(MySqlPolicy.TxMode.AUTOCOMMIT_FIRST.configName().equals("autocommit_first"));
    }
}
