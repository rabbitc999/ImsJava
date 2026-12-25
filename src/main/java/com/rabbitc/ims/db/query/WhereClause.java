package com.rabbitc.ims.db.query;

import com.rabbitc.ims.common.meta.OperatorType;
import java.util.List;

/**
 * 通用 Mapper XML 投递的单个 WHERE 条件。
 * {@code column} 必须是已经由 {@link com.rabbitc.ims.common.meta.ModelMeta#resolve(String)} 校验
 * 并经 {@link com.rabbitc.ims.db.dialect.SqlDialect#quote(String)} 转义的标识符（可带表别名），
 * {@code operator} 与 {@code symbol} 只能由 {@link OperatorType} 派生，业务值一律走 {@code #{}} 绑定。
 *
 * @param column   已白名单校验并加引号的列表达式
 * @param operator {@link OperatorType} 枚举名，XML 按此分派不同子句形态
 * @param symbol   {@link OperatorType#symbol()} 给出的安全比较符号，仅用于普通比较分支
 * @param value    单个绑定值；LIKE 系列已按操作符补全通配符
 * @param values   IN / NOT IN 的绑定值列表
 */
public record WhereClause(String column, String operator, String symbol, Object value, List<Object> values) {

    /** 构造并 defensive copy 集合字段，防止外部后续修改条件值。 */
    public WhereClause {
        values = values == null ? List.of() : List.copyOf(values);
    }

    /** 构造普通比较条件（EQ/NE/GT/LT/GTE/LTE），符号仅取自 OperatorType。 */
    public static WhereClause comparison(String column, OperatorType op, Object value) {
        return new WhereClause(column, op.name(), op.symbol(), value, List.of());
    }

    /** 构造文本模糊匹配条件，XML 侧统一使用 {@code LOWER(col) LIKE LOWER(#{wc.value})}。 */
    public static WhereClause textMatch(String column, OperatorType op, String value) {
        return new WhereClause(column, op.name(), op.symbol(), op.decorate(value), List.of());
    }

    /** 构造空值判断条件，无需绑定参数。 */
    public static WhereClause nullCheck(String column, OperatorType op) {
        return new WhereClause(column, op.name(), op.symbol(), null, List.of());
    }

    /** 构造集合包含条件，每个元素单独绑定一个占位符。 */
    public static WhereClause in(String column, OperatorType op, List<Object> values) {
        return new WhereClause(column, op.name(), op.symbol(), null, values);
    }
}
