package com.rabbitc.ims.infra;

import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;

/**
 * 统一的异步业务事件信封，事件编号为 UUID v4 文本。
 *
 * @param eventId 事件编号
 * @param eventType 事件类型，例如 dissertation.stage.submitted
 * @param occurredAt 发生时间，格式 yyyy-MM-dd HH:mm:ss
 * @param payload 事件载荷，内容为 JSON 文本
 */
public record EventEnvelope(String eventId, String eventType, String occurredAt, String payload) {

    /** 事件时间格式。 */
    private static final DateTimeFormatter TIME_FORMAT =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /**
     * 构造一条新事件并生成编号与发生时间。
     *
     * @param eventType 事件类型，空值按空字符串处理
     * @param payload JSON 载荷，空值按空对象处理
     * @return 事件信封
     */
    public static EventEnvelope of(String eventType, String payload) {
        String type = eventType == null ? "" : eventType.trim();
        String body = payload == null || payload.isBlank() ? "{}" : payload;
        return new EventEnvelope(UUID.randomUUID().toString(), type,
                LocalDateTime.now().format(TIME_FORMAT), body);
    }
}
