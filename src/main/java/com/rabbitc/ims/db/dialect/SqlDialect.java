package com.rabbitc.ims.db.dialect;

import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.RustType;

/**
 * SQL 方言能力集合：封装标识符引用、占位符、列类型、文本转换、分页与冲突更新语法。
 * 所有入参中的标识符都必须来自 {@link com.rabbitc.ims.common.meta.ModelMeta} 白名单，
 * 业务值一律通过占位符绑定，不得拼接进 SQL 文本。
 */
public interface SqlDialect {

    /** 返回当前方言种类。 */
    Dialect kind();

    /** 转义并包裹 SQL 标识符，保留大小写并中和引号注入片段。 */
    String quote(String identifier);

    /** 生成第 {@code index} 个（从 1 开始）参数的绑定占位符。 */
    String placeholder(int index);

    /** 按承载类型给出物理列类型；主键字段统一带 {@code PRIMARY KEY} 约束。 */
    String columnType(RustType rust, FieldDef field);

    /** 把表达式显式转换成无长度限制的文本类型。 */
    String textCast(String expr);

    /** 生成布尔字面量，仅供元数据或常量 SQL 片段使用，业务值仍应参数绑定。 */
    String boolLiteral(boolean value);

    /** 生成分页子句；入参为已校验的整数，负值按 0 处理，只输出数字字面量。 */
    String limitOffset(Long limit, Long offset);

    /** 生成数据库当前时间表达式。 */
    String nowExpr();

    /** 生成冲突更新后缀（不含前导空格），入参均为元数据列名，已由调用方校验。 */
    String upsertSuffix(String[] conflictColumns, String[] updateColumns);
}
