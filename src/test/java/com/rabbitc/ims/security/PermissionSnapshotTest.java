package com.rabbitc.ims.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.FieldType;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.ModelPermission;
import com.rabbitc.ims.common.meta.RustType;
import com.rabbitc.ims.common.meta.Validator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** 权限快照与数据范围判定的单元测试。 */
class PermissionSnapshotTest {

    /** 验证权限点判定与超级管理员兜底。 */
    @Test
    void hasPermission() {
        PermissionSnapshot normal = snapshot(ModelPermission.NORMAL, Set.of("model:read"), DataScope.SELF);
        assertTrue(normal.hasPermission("model:read"));
        assertFalse(normal.hasPermission("model:write"));
        assertFalse(normal.hasPermission(null));
        assertFalse(normal.hasPermission(""));

        PermissionSnapshot superAdmin = snapshot(ModelPermission.SUPER_ADMIN, Set.of(), DataScope.ALL);
        assertTrue(superAdmin.hasPermission("any:code"));
    }

    /** 验证等级判定与 FORBIDDEN 不可达口径。 */
    @Test
    void levelGranted() {
        PermissionSnapshot user = snapshot(ModelPermission.TEACHER, Set.of(), DataScope.DEPT);
        assertTrue(user.levelGranted(ModelPermission.STUDENT));
        assertTrue(user.levelGranted(ModelPermission.TEACHER));
        assertFalse(user.levelGranted(ModelPermission.ADMIN));
        assertFalse(user.levelGranted(ModelPermission.FORBIDDEN));
        assertTrue(user.levelGranted(ModelPermission.LEAST));
        assertTrue(user.levelGranted(ModelPermission.INHERIT));
        assertTrue(user.isAdminLevel() == false);

        PermissionSnapshot abnormal = new PermissionSnapshot(
            "u", Integer.MAX_VALUE, 1, null, null, Set.of(), Set.of(), DataScope.ALL, null);
        assertFalse(abnormal.levelGranted(ModelPermission.FORBIDDEN), "FORBIDDEN 对任何等级均不可达");
        assertTrue(abnormal.isAdminLevel());
    }

    /** 验证侧别与入口判定。 */
    @Test
    void sideAndEntry() {
        PermissionSnapshot admin = snapshot(ModelPermission.ADMIN, Set.of(), DataScope.ALL);
        assertTrue(admin.isAdminSide());
        assertFalse(admin.isPortal("student"));

        PermissionSnapshot teacher = new PermissionSnapshot(
            "u", 2, 1, "portal", "teacher", Set.of(), Set.of(), DataScope.SELF, "d1");
        assertFalse(teacher.isAdminSide());
        assertTrue(teacher.isPortal("teacher"));
        assertFalse(teacher.isPortal("student"));
    }

    /** 验证全部范围与管理员等级不受行过滤限制。 */
    @Test
    void visibleRowAllAndAdmin() {
        ModelMeta meta = metaWith("deptId", "createBy");
        PermissionSnapshot all = snapshot(ModelPermission.NORMAL, Set.of(), DataScope.ALL);
        assertTrue(all.visibleRow(meta, Map.of("deptId", "other-dept", "createBy", "other-user")));

        PermissionSnapshot admin = snapshot(ModelPermission.ADMIN, Set.of(), DataScope.SELF);
        assertTrue(admin.visibleRow(meta, Map.of("deptId", "other-dept", "createBy", "other-user")));
    }

    /** 验证部门范围与 Rust visible_row 口径一致。 */
    @Test
    void visibleRowDeptScope() {
        ModelMeta withDept = metaWith("deptId");
        ModelMeta withoutDept = metaWith("createBy");
        PermissionSnapshot dept = new PermissionSnapshot(
            "u1", 2, 1, null, null, Set.of(), Set.of(), DataScope.DEPT, "d1");
        assertTrue(dept.visibleRow(withDept, Map.of("deptId", "d1")));
        assertFalse(dept.visibleRow(withDept, Map.of("deptId", "d2")));
        assertFalse(dept.visibleRow(withDept, Map.of()));
        assertTrue(dept.visibleRow(withoutDept, Map.of("createBy", "other-user")));
        assertTrue(dept.visibleRow(Map.of("deptId", "d1")));
        assertFalse(dept.visibleRow(Map.of("deptId", "d2")));

        PermissionSnapshot noDept = new PermissionSnapshot(
            "u1", 2, 1, null, null, Set.of(), Set.of(), DataScope.DEPT, null);
        assertTrue(noDept.visibleRow(withDept, Map.of()), "与 Rust Option 相等口径一致");
    }

    /** 验证个人范围按 createBy 过滤并支持数值型文本。 */
    @Test
    void visibleRowSelfScope() {
        ModelMeta withCreator = metaWith("createBy");
        ModelMeta withoutCreator = metaWith("deptId");
        PermissionSnapshot self = snapshot(ModelPermission.NORMAL, Set.of(), DataScope.SELF);
        assertTrue(self.visibleRow(withCreator, Map.of("createBy", "u1")));
        assertTrue(self.visibleRow(withCreator, Map.of("createBy", 42)) == false);
        assertFalse(self.visibleRow(withCreator, Map.of("createBy", "u2")));
        assertFalse(self.visibleRow(withCreator, Map.of()));
        assertTrue(self.visibleRow(withoutCreator, Map.of("deptId", "d2")));
    }

    /** 验证集合不可变与空值规范化。 */
    @Test
    void immutableCollections() {
        PermissionSnapshot snapshot = new PermissionSnapshot(
            null, 0, 0, null, null, null, null, null, null);
        assertEquals("", snapshot.uid());
        assertEquals(DataScope.SELF, snapshot.dataScope());
        assertTrue(snapshot.roles().isEmpty());
        assertTrue(snapshot.permissions().isEmpty());
        assertThrows(UnsupportedOperationException.class, () -> snapshot.roles().add("r1"));
        assertThrows(UnsupportedOperationException.class, () -> snapshot.permissions().add("p1"));
    }

    /** 验证数据范围解析、展示标签与宽窄合并。 */
    @Test
    void dataScopeParsingAndMerge() {
        assertEquals(DataScope.ALL, DataScope.parse("ALL"));
        assertEquals(DataScope.DEPT, DataScope.parse("DEPT"));
        assertEquals(DataScope.SELF, DataScope.parse("SELF"));
        assertEquals(DataScope.SELF, DataScope.parse("UNKNOWN"));
        assertEquals(DataScope.SELF, DataScope.parse(null));
        assertEquals("ALL", DataScope.ALL.asStr());
        assertEquals("全部数据", DataScope.ALL.label());
        assertEquals("本部门", DataScope.DEPT.label());
        assertEquals("仅本人", DataScope.SELF.label());
        assertTrue(DataScope.SELF.rank() < DataScope.DEPT.rank());
        assertTrue(DataScope.DEPT.rank() < DataScope.ALL.rank());
        assertEquals(DataScope.ALL, DataScope.SELF.wider(DataScope.ALL));
        assertEquals(DataScope.DEPT, DataScope.DEPT.wider(DataScope.SELF));
        assertEquals(DataScope.SELF, DataScope.SELF.wider(null));
    }

    /** 构造指定等级、权限点与数据范围的快照。 */
    private static PermissionSnapshot snapshot(int level, Set<String> permissions, DataScope scope) {
        return new PermissionSnapshot("u1", level, 1, null, null, Set.of("role-1"), permissions, scope, "d1");
    }

    /** 构造仅声明给定字段名的模型元数据。 */
    private static ModelMeta metaWith(String... fieldNames) {
        List<FieldDef> fields = java.util.Arrays.stream(fieldNames)
            .map(name -> new FieldDef(name, name, name, FieldType.STRING, 0, false, true,
                ModelPermission.LEAST, ModelPermission.FORBIDDEN, RustType.STR,
                null, null, null, false, Validator.NONE))
            .toList();
        return new ModelMeta("demo", "演示", "demo_table", "", "", 0, 0, 0, null, null, null, fields);
    }
}
