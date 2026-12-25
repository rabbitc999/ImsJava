package com.rabbitc.ims.db.query;

import com.rabbitc.ims.common.meta.OperatorType;

/**
 * 单个过滤条件，{@code field} 只允许来自 {@link com.rabbitc.ims.common.meta.ModelMeta#resolve(String)} 白名单。
 *
 * @param field 字段名或物理列名，构建语句时解析为元数据列名
 * @param op    比较操作符
 * @param value 绑定参数值；IN / NOT IN 时可为逗号分隔文本或集合
 */
public record Condition(String field, OperatorType op, Object value) {

    /** 构造过滤条件，操作符为空时按等值处理。 */
    public Condition {
        if (op == null) {
            op = OperatorType.EQ;
        }
    }
}
