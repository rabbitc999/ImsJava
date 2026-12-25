package com.rabbitc.ims.security;

import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.ModelPermission;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 每次请求从数据库重建的只读权限快照，与 Rust 侧 {@code LoginUser} 的判定口径保持一致。
 *
 * <p>字段映射：{@code uid} 对应 Rust {@code id}，{@code version} 对应 {@code tokenVersion}，
 * {@code entry} 对应 {@code portal}，{@code side} 对应令牌中的侧别（缺省按 {@code admin}）。
 * 角色与权限集合在构造时做不可变拷贝，避免快照在请求处理期间被篡改。
 */
public record PermissionSnapshot(
    /** 用户主键，空串表示无效身份。 */
    String uid,
    /** 用户权限等级，取所有角色等级的最大值；无角色时为 0。 */
    int level,
    /** 令牌版本号，改密或退出登录时递增以作废旧令牌。 */
    long version,
    /** 令牌侧别，{@code null} 或 {@code admin} 表示管理端，{@code portal} 表示用户侧。 */
    String side,
    /** 用户侧入口编号，如教师端或学生端；管理端为 {@code null}。 */
    String entry,
    /** 角色主键集合，只读。 */
    Set<String> roles,
    /** 权限点编码集合，只读。 */
    Set<String> permissions,
    /** 数据范围，取所有角色范围的最宽档；无角色时为 {@link DataScope#SELF}。 */
    DataScope dataScope,
    /** 所属部门编号，未分配时为 {@code null}。 */
    String deptId
) {

    /**
     * 规范化快照并防御性拷贝集合，确保实例不可变。
     *
     * @param uid         用户主键
     * @param level       用户权限等级
     * @param version     令牌版本号
     * @param side        令牌侧别
     * @param entry       用户侧入口编号
     * @param roles       角色主键集合
     * @param permissions 权限点编码集合
     * @param dataScope   数据范围
     * @param deptId      所属部门编号
     */
    public PermissionSnapshot {
        uid = uid == null ? "" : uid;
        roles = roles == null ? Set.of() : Set.copyOf(roles);
        permissions = permissions == null ? Set.of() : Set.copyOf(permissions);
        dataScope = dataScope == null ? DataScope.SELF : dataScope;
    }

    /**
     * 是否拥有指定权限点；超级管理员恒为真，避免把自己锁死。
     *
     * <p>边界：{@code null} 或空编码返回 {@code false}；普通用户仅按权限点集合判定，
     * 与 Rust {@code LoginUser::has} 一致。
     *
     * @param code 权限点编码
     * @return 拥有权限时返回 {@code true}
     */
    public boolean hasPermission(String code) {
        if (code == null || code.isEmpty()) {
            return false;
        }
        return level >= ModelPermission.SUPER_ADMIN || permissions.contains(code);
    }

    /**
     * 是否达到要求的模型权限等级，按 {@link ModelPermission#granted(int, int)} 比较。
     *
     * <p>边界：{@link ModelPermission#FORBIDDEN} 对任何用户都不可达（即使等级异常为 {@code Integer.MAX_VALUE}），
     * 与 Rust {@code LoginUser::reaches} 一致；其余等级按数值越大权限越高判定。
     *
     * @param required 要求的权限等级
     * @return 满足要求时返回 {@code true}
     */
    public boolean levelGranted(int required) {
        return required != ModelPermission.FORBIDDEN && ModelPermission.granted(required, level);
    }

    /**
     * 是否达到管理员等级（{@link ModelPermission#ADMIN}）。
     *
     * <p>与 Rust {@code LoginUser::is_admin_level} 一致：管理员等级及以上在数据范围判定中不受行过滤限制。
     *
     * @return 等级达到管理员档返回 {@code true}
     */
    public boolean isAdminLevel() {
        return level >= ModelPermission.ADMIN;
    }

    /**
     * 是否管理端身份，缺省侧别按管理端处理以兼容历史令牌。
     *
     * @return 侧别为 {@code null} 或 {@code admin} 时返回 {@code true}
     */
    public boolean isAdminSide() {
        return side == null || "admin".equals(side);
    }

    /**
     * 是否为指定入口的用户侧身份。
     *
     * @param portal 期望的入口编号
     * @return 侧别为 {@code portal} 且入口编号匹配时返回 {@code true}
     */
    public boolean isPortal(String entry) {
        return "portal".equals(side) && entry != null && entry.equals(this.entry);
    }

    /**
     * 按模型元数据判断单行数据是否可见，与 Rust {@code CrudService::visible_row} 严格同步，
     * 防止已知主键越权读写。
     *
     * <p>判定顺序：全部范围或管理员等级直接可见；部门范围在模型声明 {@code deptId} 时比较行部门与用户部门；
     * 个人范围在模型声明 {@code createBy} 时比较行创建人与用户主键。
     * 部门或个人字段未在模型中声明时对应范围不做过滤，与 Rust 侧一致。
     *
     * @param meta 模型元数据，{@code null} 时按行内是否出现对应字段推断
     * @param row  数据行，值为字符串或数字时按文本比较
     * @return 可见返回 {@code true}
     */
    public boolean visibleRow(ModelMeta meta, Map<String, ?> row) {
        boolean hasDeptField = meta != null ? meta.field("deptId") != null : row != null && row.containsKey("deptId");
        boolean hasCreatorField = meta != null ? meta.field("createBy") != null : row != null && row.containsKey("createBy");
        return visibleRow(row, hasDeptField, hasCreatorField);
    }

    /**
     * 按行数据判断可见性，等价于不传模型元数据时根据行内字段推断字段是否存在。
     *
     * @param row 数据行，值为字符串或数字时按文本比较
     * @return 可见返回 {@code true}
     */
    public boolean visibleRow(Map<String, ?> row) {
        return visibleRow(null, row);
    }

    // ---- 行可见性 ----

    /**
     * 按数据范围与模型字段声明执行行级判定。
     *
     * @param row             数据行
     * @param hasDeptField    模型是否声明 {@code deptId}
     * @param hasCreatorField 模型是否声明 {@code createBy}
     * @return 可见返回 {@code true}
     */
    private boolean visibleRow(Map<String, ?> row, boolean hasDeptField, boolean hasCreatorField) {
        DataScope scope = dataScope;
        if (scope == DataScope.ALL || isAdminLevel()) {
            return true;
        }
        if (scope == DataScope.DEPT) {
            return !hasDeptField || Objects.equals(textOf(row, "deptId"), deptId);
        }
        return !hasCreatorField || Objects.equals(textOf(row, "createBy"), uid);
    }

    /**
     * 从行数据读取字符串或数字文本，与 Rust {@code auth::text} 一致。
     *
     * @param row 数据行
     * @param key 字段名
     * @return 文本值，缺失或类型不符时返回 {@code null}
     */
    private static String textOf(Map<String, ?> row, String key) {
        if (row == null) {
            return null;
        }
        Object value = row.get(key);
        if (value instanceof String s) {
            return s;
        }
        if (value instanceof Number n) {
            return String.valueOf(n);
        }
        return null;
    }
}
