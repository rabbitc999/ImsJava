package com.rabbitc.ims.server.config;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 验证种子脚本字面量拆分与连接串脱敏，确保导入过程不误切字符串中的逗号与转义引号。 */
class SeedImporterTest {

    /** 含逗号、转义单引号与空值的字面量列表应被准确拆分。 */
    @Test
    void splitValuesHandlesQuotesAndEscapes() {
        List<String> values = SeedImporter.splitValues(
                "1, '面向人工智能、数据科学与大数据相关课题', '示例''说明', NULL");
        assertEquals(List.of("1", "面向人工智能、数据科学与大数据相关课题", "示例'说明", "NULL"), values);
    }

    /** 连接串脱敏不应泄露账号与密码。 */
    @Test
    void redactUrlHidesCredentials() {
        String redacted = SeedImporter.redactUrl("postgres://postgres:secret@127.0.0.1:5432/ims_rust");
        assertEquals("postgres://postgres:***@127.0.0.1:5432/ims_rust", redacted);
        assertTrue(!redacted.contains("secret"));
    }
}
