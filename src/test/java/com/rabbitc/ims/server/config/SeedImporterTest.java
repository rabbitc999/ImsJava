package com.rabbitc.ims.server.config;

import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.RustType;
import com.rabbitc.ims.core.model.ModelCatalog;
import com.rabbitc.ims.db.dialect.Dialect;
import org.junit.jupiter.api.Test;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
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

    /** 按元数据字段类型绑定种子字面量，避免文本布尔值在 MySQL 严格模式下写入整数列失败。 */
    @Test
    void bindValueMapsTypedLiteralsForMySql() throws Exception {
        FieldDef boolField = fieldOf(RustType.BOOL);
        FieldDef intField = fieldOf(RustType.INT);
        FieldDef decimalField = fieldOf(RustType.DECIMAL);
        FieldDef strField = fieldOf(RustType.STR);
        assertNotNull(boolField);
        assertNotNull(intField);
        assertNotNull(decimalField);
        assertNotNull(strField);
        try (Connection connection = DriverManager.getConnection("jdbc:sqlite::memory:");
             Statement st = connection.createStatement()) {
            st.execute("CREATE TABLE t (enabled INTEGER, sort_no INT, score DECIMAL(18,4), name VARCHAR(64))");
            try (PreparedStatement ps = connection.prepareStatement(
                    "INSERT INTO t (enabled, sort_no, score, name) VALUES (?, ?, ?, ?)")) {
                SeedImporter.bindValue(ps, 1, "true", boolField, Dialect.MYSQL);
                SeedImporter.bindValue(ps, 2, "7", intField, Dialect.MYSQL);
                SeedImporter.bindValue(ps, 3, "95.5000", decimalField, Dialect.MYSQL);
                SeedImporter.bindValue(ps, 4, "示例", strField, Dialect.MYSQL);
                ps.executeUpdate();
            }
            try (ResultSet rs = st.executeQuery("SELECT enabled, sort_no, score, name FROM t")) {
                assertTrue(rs.next());
                assertEquals(1, rs.getInt("enabled"));
                assertEquals(7, rs.getInt("sort_no"));
                assertEquals(95.5, rs.getDouble("score"), 0.0001);
                assertEquals("示例", rs.getString("name"));
            }
        }
    }

    /** 从模型目录取指定承载类型的首个字段，避免测试重复声明元数据。 */
    private static FieldDef fieldOf(RustType rust) {
        for (var meta : ModelCatalog.all()) {
            for (FieldDef field : meta.fields) {
                if (field.rust == rust) {
                    return field;
                }
            }
        }
        return null;
    }
}
