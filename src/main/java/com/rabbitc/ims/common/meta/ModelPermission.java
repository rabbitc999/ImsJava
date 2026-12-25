package com.rabbitc.ims.common.meta;

/**
 * 模型权限等级，数值越大权限越高；权限默认拒绝，比较基于整数大小。
 */
public final class ModelPermission {

    /** 最低等级，用于字段默认不可见或不可编辑。 */
    public static final int LEAST = Integer.MIN_VALUE;
    /** 继承模型级权限，常用于字段级回退。 */
    public static final int INHERIT = Integer.MIN_VALUE + 1;
    /** 学生档。 */
    public static final int STUDENT = 0;
    /** 普通员工档。 */
    public static final int NORMAL = 1;
    /** 教师档。 */
    public static final int TEACHER = 2;
    /** 管理员档。 */
    public static final int ADMIN = 3;
    /** 超级管理员档。 */
    public static final int SUPER_ADMIN = 4;
    /** 任何用户都不可达，用于彻底禁止访问。 */
    public static final int FORBIDDEN = Integer.MAX_VALUE;

    /** 工具类不允许实例化。 */
    private ModelPermission() {}

    /**
     * 判断给定等级是否满足本权限要求。
     *
     * @param required 需要的等级
     * @param userLevel 用户实际等级
     * @return 满足时返回 true
     */
    public static boolean granted(int required, int userLevel) {
        return userLevel >= required;
    }
}
