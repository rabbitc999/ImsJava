package com.rabbitc.ims.common.meta;

/**
 * 字段承载类型，决定物理列类型映射与请求参数、查询结果的转换口径。
 * 保留与 Rust 侧一致的名称，便于逐项对照移植。
 */
public enum RustType {
    /** 文本或字符串值。 */
    STR,
    /** 32 位整数。 */
    INT,
    /** 64 位整数。 */
    LONG,
    /** 十进制小数。 */
    DECIMAL,
    /** 布尔值。 */
    BOOL,
    /** 仅日期。 */
    DATE,
    /** 日期时间。 */
    DATE_TIME,
    /** 二进制内容。 */
    BYTES,
    /** 枚举常量名。 */
    ENUM
}
