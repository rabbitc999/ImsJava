package com.rabbitc.ims.core.model;

import com.fasterxml.jackson.annotation.JsonProperty;
import java.util.List;
import java.util.Map;

/**
 * 通用分页响应，字段与现网一致，供管理端与导出服务共用。
 *
 * @param rows  当前页记录，字段名使用业务字段名而非物理列名
 * @param total 符合条件的总条数
 * @param page  当前页码，从 1 开始
 * @param size  每页条数
 * @param pages 总页数
 */
public record PageResult(
        List<Map<String, Object>> rows,
        long total,
        long page,
        long size,
        @JsonProperty("pages") long pages
) {}
