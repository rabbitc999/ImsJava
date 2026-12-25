package com.rabbitc.ims.infra;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.time.Duration;
import java.util.Optional;

/**
 * 基于 Redis 的业务缓存实现；统一加键前缀，异常时静默降级而不中断业务。
 *
 * <p>健康检查只返回中文状态说明，不输出连接串、口令或内部异常类名。
 */
public class RedisCache implements Cache {

    /** 本地日志器，仅记录非敏感降级提示。 */
    private static final Logger LOG = LoggerFactory.getLogger(RedisCache.class);

    /** Redis 字符串操作模板。 */
    private final StringRedisTemplate template;
    /** 缓存键前缀，用于多环境隔离。 */
    private final String prefix;
    /** 默认有效期秒数，0 表示永不过期。 */
    private final long defaultTtlSecs;

    /**
     * 构造 Redis 缓存。
     *
     * @param template Redis 字符串模板
     * @param prefix 缓存键前缀
     * @param defaultTtlSecs 默认有效期秒数
     */
    public RedisCache(StringRedisTemplate template, String prefix, long defaultTtlSecs) {
        this.template = template;
        this.prefix = prefix == null ? "" : prefix;
        this.defaultTtlSecs = Math.max(0, defaultTtlSecs);
    }

    /**
     * 为业务键拼接统一前缀。
     *
     * @param key 业务键
     * @return 带前缀的缓存键
     */
    private String prefixed(String key) {
        return prefix + (key == null ? "" : key);
    }

    /**
     * 按参数与默认 TTL 规则计算有效秒数。
     *
     * @param ttlSecs 显式有效期秒数
     * @return 有效秒数，0 表示不过期
     */
    private long effectiveTtl(long ttlSecs) {
        return Math.max(0, ttlSecs == 0 ? defaultTtlSecs : ttlSecs);
    }

    /** 读取键值；后端不可用时返回空。 */
    @Override
    public Optional<String> get(String key) {
        try {
            return Optional.ofNullable(template.opsForValue().get(prefixed(key)));
        } catch (RuntimeException ex) {
            LOG.warn("Redis 读取失败，按缓存未命中处理：{}", ex.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /** 写入键值；TTL 大于 0 时设置过期时间。 */
    @Override
    public void set(String key, String value, long ttlSecs) {
        try {
            long ttl = effectiveTtl(ttlSecs);
            if (ttl > 0) {
                template.opsForValue().set(prefixed(key), value, Duration.ofSeconds(ttl));
            } else {
                template.opsForValue().set(prefixed(key), value);
            }
        } catch (RuntimeException ex) {
            LOG.warn("Redis 写入失败，已忽略：{}", ex.getClass().getSimpleName());
        }
    }

    /** 删除指定键。 */
    @Override
    public void delete(String key) {
        try {
            template.delete(prefixed(key));
        } catch (RuntimeException ex) {
            LOG.warn("Redis 删除失败，已忽略：{}", ex.getClass().getSimpleName());
        }
    }

    /** 原子递增；首次写入时设置 TTL，后续递增保留原有过期时间。 */
    @Override
    public long incr(String key, long ttlSecs) {
        try {
            String fullKey = prefixed(key);
            Long result = template.opsForValue().increment(fullKey);
            long value = result == null ? 1L : result;
            long ttl = effectiveTtl(ttlSecs);
            if (value == 1L && ttl > 0) {
                template.expire(fullKey, Duration.ofSeconds(ttl));
            }
            return value;
        } catch (RuntimeException ex) {
            LOG.warn("Redis 递增失败，按首次计数处理：{}", ex.getClass().getSimpleName());
            return 1L;
        }
    }

    /** 只读探测 Redis 连通性；异常时返回连接异常提示而不泄露凭据。 */
    @Override
    public InfraHealth health() {
        try {
            template.hasKey(prefixed("__health__"));
            return new InfraHealth("redis", true, "运行正常");
        } catch (RuntimeException ex) {
            LOG.warn("Redis 健康检查失败：{}", ex.getClass().getSimpleName());
            return new InfraHealth("redis", false, "连接异常，请检查服务配置");
        }
    }
}
