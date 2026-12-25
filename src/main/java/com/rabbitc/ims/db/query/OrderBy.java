package com.rabbitc.ims.db.query;

/**
 * 单个排序项，{@code field} 只允许来自元数据白名单。
 *
 * @param field 字段名或物理列名
 * @param desc  true 表示降序，false 表示升序
 */
public record OrderBy(String field, boolean desc) {
}
