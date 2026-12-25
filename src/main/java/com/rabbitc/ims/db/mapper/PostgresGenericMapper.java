package com.rabbitc.ims.db.mapper;

import org.apache.ibatis.annotations.Mapper;

/**
 * PostgreSQL 通用 Mapper，对应 {@code mapper/postgres/GenericMapper.xml}。
 * 使用双引号标识符、{@code $n} 参数绑定、{@code LIMIT/OFFSET} 与 {@code ON CONFLICT ... EXCLUDED}。
 */
@Mapper
public interface PostgresGenericMapper extends GenericMapper {
}
