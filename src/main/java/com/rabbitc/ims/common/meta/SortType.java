package com.rabbitc.ims.common.meta;

/**
 * 排序方向；请求中仅接受 ASC / DESC，其他取值按升序兜底。
 */
public enum SortType {
    /** 升序。 */
    ASC("ASC"),
    /** 降序。 */
    DESC("DESC");

    /** SQL 关键字。 */
    private final String sql;

    /**
     * 构造排序方向。
     *
     * @param sql SQL 关键字
     */
    SortType(String sql) {
        this.sql = sql;
    }

    /** 返回 SQL 关键字。 */
    public String sql() {
        return sql;
    }

    /**
     * 解析排序方向，未知时按升序处理。
     *
     * @param raw 原始值
     * @return 排序方向
     */
    public static SortType parse(String raw) {
        return "DESC".equalsIgnoreCase(raw == null ? "" : raw.trim()) ? DESC : ASC;
    }
}
