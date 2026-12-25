package com.rabbitc.ims.db.query;

import java.util.List;

/**
 * 一条完整的 SQL 语句与按占位符顺序排列的绑定参数。
 * 参数个数必须与 SQL 中的占位符个数一致，业务值一律不直接拼入 SQL 文本。
 *
 * @param sql    SQL 语句文本，标识符来自元数据白名单并经方言转义
 * @param params 与占位符一一对应的绑定参数列表
 */
public record SqlStatement(String sql, List<Object> params) {

    /** 构造不可变语句对象， defensive copy 避免外部改动参数列表导致顺序错位。 */
    public SqlStatement {
        params = params == null ? List.of() : List.copyOf(params);
    }
}
