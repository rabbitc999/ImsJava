package com.rabbitc.ims.security;

/**
 * 数据范围三档，与 Rust 侧 {@code ims_security::login_user::DataScope} 及模型枚举选项顺序一致。
 *
 * <p>模型层权限决定「能不能进这张表」，数据范围决定「进来后能看见哪些行」。
 * 声明顺序对应下拉选项展示顺序（ALL / DEPT / SELF）；权限宽窄顺序由 {@link #rank()} 定义，
 * 与 Rust 派生 {@code Ord} 一致：{@code SELF(0) < DEPT(1) < ALL(2)}，多角色合并时取最宽档。
 */
public enum DataScope {

    /** 全部数据。 */
    ALL("全部数据"),
    /** 本部门数据。 */
    DEPT("本部门"),
    /** 仅本人创建的数据。 */
    SELF("仅本人");

    /** 中文展示标签。 */
    private final String label;

    /**
     * 构造数据范围常量。
     *
     * @param label 中文展示标签
     */
    DataScope(String label) {
        this.label = label;
    }

    /**
     * 从库里的常量名解析数据范围，未知值或空值按最窄档 {@link #SELF} 处理（默认拒绝）。
     *
     * @param raw 常量名，通常为 {@code ALL} / {@code DEPT} / {@code SELF}
     * @return 解析结果，未知值返回 {@link #SELF}
     */
    public static DataScope parse(String raw) {
        if ("ALL".equals(raw)) {
            return ALL;
        }
        if ("DEPT".equals(raw)) {
            return DEPT;
        }
        return SELF;
    }

    /** 返回常量名，与落库值及 Rust {@code as_str()} 一致。 */
    public String asStr() {
        return name();
    }

    /** 返回中文展示标签，与 Rust 字符串目录口径一致。 */
    public String label() {
        return label;
    }

    /**
     * 返回权限宽窄序号，用于取多角色的最宽范围。
     *
     * @return {@link #SELF} 为 0，{@link #DEPT} 为 1，{@link #ALL} 为 2
     */
    public int rank() {
        return switch (this) {
            case SELF -> 0;
            case DEPT -> 1;
            case ALL -> 2;
        };
    }

    /**
     * 返回两个范围中更宽的一档，对应 Rust 侧的 {@code scope.max(...)} 合并逻辑。
     *
     * @param other 另一个范围，{@code null} 时返回当前范围
     * @return 更宽的数据范围
     */
    public DataScope wider(DataScope other) {
        return other == null || this.rank() >= other.rank() ? this : other;
    }
}
