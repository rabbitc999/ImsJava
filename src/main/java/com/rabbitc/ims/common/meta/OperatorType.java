package com.rabbitc.ims.common.meta;

/**
 * 查询操作符：解析请求参数中的 {@code op_字段}，并给出 SQL 符号与参数形态。
 */
public enum OperatorType {
    /** 等值比较。 */
    EQ("="),
    /** 不等比较。 */
    NE("<>"),
    /** 大于。 */
    GT(">"),
    /** 小于。 */
    LT("<"),
    /** 大于等于。 */
    GTE(">="),
    /** 小于等于。 */
    LTE("<="),
    /** 包含匹配。 */
    LIKE("LIKE"),
    /** 不包含匹配。 */
    NOT_LIKE("NOT LIKE"),
    /** 前缀匹配。 */
    STARTS_WITH("LIKE"),
    /** 后缀匹配。 */
    ENDS_WITH("LIKE"),
    /** 为空判断，不带参数值。 */
    IS_NULL("IS NULL"),
    /** 非空判断，不带参数值。 */
    IS_NOT_NULL("IS NOT NULL"),
    /** 集合包含。 */
    IN("IN"),
    /** 集合不包含。 */
    NOT_IN("NOT IN");

    /** SQL 比较符号。 */
    private final String symbol;

    /**
     * 构造操作符。
     *
     * @param symbol SQL 比较符号
     */
    OperatorType(String symbol) {
        this.symbol = symbol;
    }

    /**
     * 从请求参数解析操作符，兼容旧版枚举名与驼峰写法，未知时按等值处理。
     *
     * @param raw 请求中 {@code op_字段} 的原始值
     * @return 解析后的操作符
     */
    public static OperatorType parse(String raw) {
        String key = raw == null ? "" : raw.trim().toUpperCase(java.util.Locale.ROOT);
        return switch (key) {
            case "NE" -> NE;
            case "GT" -> GT;
            case "LT" -> LT;
            case "GTE", "GE" -> GTE;
            case "LTE", "LE" -> LTE;
            case "LIKE", "CONTAINS" -> LIKE;
            case "NOT_LIKE", "NOTLIKE" -> NOT_LIKE;
            case "STARTS_WITH", "STARTSWITH" -> STARTS_WITH;
            case "ENDS_WITH", "ENDSWITH" -> ENDS_WITH;
            case "IS_NULL", "ISNULL" -> IS_NULL;
            case "IS_NOT_NULL", "ISNOTNULL" -> IS_NOT_NULL;
            case "IN" -> IN;
            case "NOT_IN", "NOTIN" -> NOT_IN;
            default -> EQ;
        };
    }

    /** 返回可直接写入 SQL 的比较符号。 */
    public String symbol() {
        return symbol;
    }

    /** 返回是否需要绑定参数，IS NULL 与 IS NOT NULL 不需要值。 */
    public boolean needsValue() {
        return this != IS_NULL && this != IS_NOT_NULL;
    }

    /** 返回是否需要集合参数，仅 IN / NOT IN 为真。 */
    public boolean needsCollection() {
        return this == IN || this == NOT_IN;
    }

    /** 返回是否为文本模糊匹配，需要两侧转小写并补全通配符。 */
    public boolean isTextMatch() {
        return this == LIKE || this == NOT_LIKE || this == STARTS_WITH || this == ENDS_WITH;
    }

    /** 按操作符给文本值补全通配符；非文本匹配原样返回。 */
    public String decorate(String value) {
        return switch (this) {
            case LIKE, NOT_LIKE -> "%" + value + "%";
            case STARTS_WITH -> value + "%";
            case ENDS_WITH -> "%" + value;
            default -> value;
        };
    }
}
