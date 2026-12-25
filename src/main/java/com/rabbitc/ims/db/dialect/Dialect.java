package com.rabbitc.ims.db.dialect;

/**
 * 支持的 SQL 方言种类，与 Rust 侧 {@code ims_db::dialect_manager::Dialect} 一一对应。
 * 方言决定标识符引用方式、参数占位符、列类型映射、分页与冲突更新语法。
 */
public enum Dialect {
    /** PostgreSQL，使用双引号标识符与 {@code $n} 编号占位符。 */
    POSTGRES,
    /** MySQL / MariaDB，使用反引号标识符与 {@code ?} 位置占位符。 */
    MYSQL,
    /** SQLite，使用双引号标识符与 {@code ?} 位置占位符。 */
    SQLITE
}
