package com.rabbitc.ims.common.meta;

/**
 * 字段语义类型，决定是否落库、如何渲染控件与如何参与查询。
 * 前端 schema 名称与历史系统枚举名保持一致。
 */
public enum FieldType {
    /** 主键列。 */
    MODEL_ID("MODEL_ID", true),
    /** 外键列，表单渲染为下拉框。 */
    ASSOCIATION_ID("ASSOCIATION_ID", true),
    /** 关联对象，不落库，查询期左连接填充。 */
    ASSOCIATION_MODEL("ASSOCIATION_MODEL", false),
    /** 聚合列，不落库。 */
    AGGREGATION("AGGREGATION", false),
    /** 字符串。 */
    STRING("STRING", true),
    /** 数值。 */
    NUMBER("NUMBER", true),
    /** 枚举，落库为常量名。 */
    ENUM("ENUM", true),
    /** 日期或时间。 */
    DATE("DATE", true),
    /** 布尔。 */
    BOOLEAN("BOOLEAN", true),
    /** 图像，文本引用或二进制。 */
    IMAGE("IMAGE", true);

    /** 前端 schema 中的类型名。 */
    private final String schemaName;
    /** 是否对应物理表中的一个真实列。 */
    private final boolean column;

    /**
     * 构造字段语义类型。
     *
     * @param schemaName 前端 schema 名称
     * @param column 是否落库为列
     */
    FieldType(String schemaName, boolean column) {
        this.schemaName = schemaName;
        this.column = column;
    }

    /** 返回前端 schema 名称。 */
    public String schemaName() {
        return schemaName;
    }

    /** 返回是否对应表中真实列。 */
    public boolean isColumn() {
        return column;
    }
}
