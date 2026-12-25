package com.rabbitc.ims.db.query;

import com.rabbitc.ims.common.meta.RustType;

/**
 * 扩展选择列，如聚合或统计表达式，用于服务层自定义查询。
 *
 * @param alias      输出别名，会自动补齐 {@code t_} 前缀
 * @param expression SQL 表达式，由服务层基于元数据构造
 * @param rust       结果的承载类型
 */
public record ExtraSelect(String alias, String expression, RustType rust) {
}
