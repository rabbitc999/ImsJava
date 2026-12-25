package com.rabbitc.ims.db.query;

/**
 * 通用 Mapper XML 投递的单个 UPDATE 赋值项。
 * {@code column} 必须是已由元数据白名单校验并经 {@link com.rabbitc.ims.db.dialect.SqlDialect#quote(String)} 转义的列名。
 *
 * @param column 已白名单校验并加引号的列名
 * @param value  绑定值，null 表示写空值
 */
public record SetClause(String column, Object value) {
}
