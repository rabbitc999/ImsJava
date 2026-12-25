package com.rabbitc.ims.infra;

import java.util.Optional;

/**
 * 业务缓存统一接口，支持进程内存与 Redis 两种后端。
 *
 * <p>TTL 约定：{@code ttlSecs == 0} 表示采用默认有效期；默认有效期也为 0 时表示永不过期。
 * 后端不可用时读写操作降级兜底，不中断业务请求。
 */
public interface Cache {

    /**
     * 读取键值；键不存在、已过期或后端不可用时返回空。
     *
     * @param key 缓存键
     * @return 缓存值
     */
    Optional<String> get(String key);

    /**
     * 写入键值并按 TTL 设置有效期。
     *
     * @param key 缓存键
     * @param value 缓存值
     * @param ttlSecs 有效期秒数，0 表示采用默认有效期
     */
    void set(String key, String value, long ttlSecs);

    /**
     * 删除指定键；后端不可用时静默忽略。
     *
     * @param key 缓存键
     */
    void delete(String key);

    /**
     * 原子递增计数；首次写入时按 TTL 设置有效期，后续递增保留原有过期时间。
     *
     * @param key 缓存键
     * @param ttlSecs 首次写入的有效期秒数，0 表示采用默认有效期
     * @return 递增后的值；后端不可用时回退为 1
     */
    long incr(String key, long ttlSecs);

    /**
     * 返回后端健康状态与中文说明，供健康检查接口使用。
     *
     * @return 健康状态
     */
    InfraHealth health();
}
