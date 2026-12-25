package com.rabbitc.ims.db.mapper;

import org.apache.ibatis.annotations.Mapper;

/**
 * MySQL / MariaDB 通用 Mapper，对应 {@code mapper/mysql/GenericMapper.xml}。
 * 使用反引号标识符、{@code ?} 参数绑定、{@code LIMIT offset, count} 与 {@code ON DUPLICATE KEY UPDATE}。
 */
@Mapper
public interface MySqlGenericMapper extends GenericMapper {
}
