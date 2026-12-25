package com.rabbitc.ims.db.mapper;

import org.apache.ibatis.annotations.Mapper;

/**
 * SQLite 通用 Mapper，对应 {@code mapper/sqlite/GenericMapper.xml}。
 * 使用双引号标识符、{@code ?} 参数绑定、仅偏移时 {@code LIMIT -1} 与 {@code ON CONFLICT ... excluded}。
 */
@Mapper
public interface SqliteGenericMapper extends GenericMapper {
}
