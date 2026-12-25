package com.rabbitc.ims.common.meta;

/**
 * 聚合函数，仅用于元数据白名单中的聚合字段。
 */
public enum SqlFunction {
    /** 计数。 */
    COUNT("COUNT"),
    /** 求和。 */
    SUM("SUM"),
    /** 平均值。 */
    AVG("AVG"),
    /** 最大值。 */
    MAX("MAX"),
    /** 最小值。 */
    MIN("MIN");

    /** SQL 函数名。 */
    private final String sqlName;

    /**
     * 构造聚合函数。
     *
     * @param sqlName SQL 函数名
     */
    SqlFunction(String sqlName) {
        this.sqlName = sqlName;
    }

    /** 返回可直接写入 SQL 的函数名。 */
    public String sqlName() {
        return sqlName;
    }
}
