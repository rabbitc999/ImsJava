package com.rabbitc.ims.core.model;

import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.FieldType;
import com.rabbitc.ims.common.meta.ModelMeta;
import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

/** 验证从 Rust 侧翻译过来的模型元数据完整、唯一且具备主键。 */
class ModelCatalogTest {

    /** 验证模型数量、key 唯一性与表名唯一性。 */
    @Test
    void catalogContainsAllModelsWithUniqueKeysAndTables() {
        List<ModelMeta> all = ModelCatalog.all();
        assertEquals(47, all.size());
        Set<String> keys = new HashSet<>();
        Set<String> tables = new HashSet<>();
        for (ModelMeta meta : all) {
            assertTrue(keys.add(meta.key), "模型 key 重复：" + meta.key);
            assertTrue(tables.add(meta.table), "物理表重复：" + meta.table);
            assertNotNull(meta.idField(), "缺少主键：" + meta.key);
            assertEquals(FieldType.MODEL_ID, meta.idField().ty, "主键类型错误：" + meta.key);
        }
        assertNotNull(ModelCatalog.byKey("department"));
        assertNotNull(ModelCatalog.byKey("user"));
        assertNotNull(ModelCatalog.byKey("disStudent"));
        assertNull(ModelCatalog.byKey("unknownModel"));
    }

    /** 验证字段总数与关键模型列名、枚举选项与校验规则准确。 */
    @Test
    void fieldsAndEnumOptionsAreTranslatedFaithfully() {
        int total = ModelCatalog.all().stream().mapToInt(m -> m.fields.size()).sum();
        assertEquals(378, total);
        ModelMeta department = ModelCatalog.byKey("department");
        assertNotNull(department);
        assertEquals("ims_department", department.table);
        assertEquals("dept_id", department.idColumn());
        FieldDef code = department.field("code");
        assertNotNull(code);
        assertEquals("dept_code", code.column);
        assertTrue(code.validator.notNull);
        assertEquals("部门编码不能为空", code.validator.notNullMsg);
        assertFalse(EnumOptions.of("RecordStatus").isEmpty());
        assertEquals("启用", EnumOptions.of("RecordStatus").get("ENABLED"));
    }
}
