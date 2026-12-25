package com.rabbitc.ims.common.meta;

import java.util.Map;

/**
 * 单个字段的元数据描述：物理列名、可见性、权限与校验规则的唯一真相源。
 * SQL 标识符只允许从本类声明的 {@link #column} 取得。
 */
public final class FieldDef {

    /** 前端与业务字段名，如 deptName。 */
    public final String name;
    /** 物理列名，如 dept_name。 */
    public final String column;
    /** 字段显示标题，用于中文校验提示与前端表头。 */
    public final String text;
    /** 字段语义类型。 */
    public final FieldType ty;
    /** 字段排序序号。 */
    public final int order;
    /** 是否固定列，固定列在表单中不可删除。 */
    public final boolean fixed;
    /** 是否默认可见。 */
    public final boolean visible;
    /** 查看权限等级。 */
    public final int lookPerm;
    /** 编辑权限等级。 */
    public final int editPerm;
    /** 承载类型，决定物理列类型。 */
    public final RustType rust;
    /** 关联模型 key，仅关联字段。 */
    public final String byModel;
    /** 枚举选项（常量名 → 中文），仅枚举字段。 */
    public final Map<String, String> byEnum;
    /** 聚合函数，仅聚合字段。 */
    public final SqlFunction function;
    /** 聚合时是否借子表外键关联。 */
    public final boolean useRelatedFk;
    /** 字段校验规则。 */
    public final Validator validator;

    /**
     * 构造字段定义。
     *
     * @param name 字段名
     * @param column 物理列名
     * @param text 显示标题
     * @param ty 语义类型
     * @param order 排序序号
     * @param fixed 是否固定列
     * @param visible 是否默认可见
     * @param lookPerm 查看权限等级
     * @param editPerm 编辑权限等级
     * @param rust 承载类型
     * @param byModel 关联模型 key
     * @param byEnum 枚举选项
     * @param function 聚合函数
     * @param useRelatedFk 是否借子表外键关联
     * @param validator 校验规则
     */
    public FieldDef(String name, String column, String text, FieldType ty, int order,
                    boolean fixed, boolean visible, int lookPerm, int editPerm, RustType rust,
                    String byModel, Map<String, String> byEnum, SqlFunction function,
                    boolean useRelatedFk, Validator validator) {
        this.name = name;
        this.column = column;
        this.text = text;
        this.ty = ty;
        this.order = order;
        this.fixed = fixed;
        this.visible = visible;
        this.lookPerm = lookPerm;
        this.editPerm = editPerm;
        this.rust = rust;
        this.byModel = byModel;
        this.byEnum = byEnum;
        this.function = function;
        this.useRelatedFk = useRelatedFk;
        this.validator = validator == null ? Validator.NONE : validator;
    }

    /** 返回该字段是否对应表中的真实列；关联对象与聚合字段不落库。 */
    public boolean isColumn() {
        return ty.isColumn();
    }

    /** 返回声明的有限长度，未声明返回 0。 */
    public int maxLength() {
        return validator.maxLength();
    }
}
