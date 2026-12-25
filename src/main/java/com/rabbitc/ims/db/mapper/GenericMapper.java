package com.rabbitc.ims.db.mapper;

import java.util.List;
import java.util.Map;

/**
 * 三套 MyBatis 通用 Mapper 的共同方法签名。
 * 所有参数 Map 必须由 {@link com.rabbitc.ims.db.query.Query#toSelectParams()}、
 * {@link com.rabbitc.ims.db.query.Query#insertParams} 等白名单辅助方法构造：
 * 其中的标识符已由 {@link com.rabbitc.ims.common.meta.ModelMeta#resolve(String)} 校验
 * 并经 {@link com.rabbitc.ims.db.dialect.SqlDialect#quote(String)} 转义，业务值一律参数绑定。
 * 本接口本身不标注 {@code @Mapper}，避免被注入没有 XML 语句的空实现。
 */
public interface GenericMapper {

    /** 按条件查询多行，返回以字段名为键的行数据。 */
    List<Map<String, Object>> selectByConditions(Map<String, Object> params);

    /** 按条件统计行数。 */
    long countByConditions(Map<String, Object> params);

    /** 按主键查询单行，不存在时返回 null。 */
    Map<String, Object> selectOneById(Map<String, Object> params);

    /** 插入一行，返回受影响行数。 */
    int insertOne(Map<String, Object> params);

    /** 按主键更新一行，返回受影响行数。 */
    int updateOneById(Map<String, Object> params);

    /** 按主键删除一行，返回受影响行数。 */
    int deleteOneById(Map<String, Object> params);

    /** 插入或按主键冲突更新一行，返回受影响行数。 */
    int upsertOne(Map<String, Object> params);
}
