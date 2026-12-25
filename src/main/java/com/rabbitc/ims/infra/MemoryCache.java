package com.rabbitc.ims.infra;

import java.time.Duration;
import java.time.Instant;
import java.util.HashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 零外部依赖的进程内存缓存：按写入序号淘汰最旧条目，并惰性清理过期条目。
 *
 * <p>所有读写都在同一把锁内完成，保证 {@link #incr} 的原子性；
 * 容量下限为 1，避免零容量导致写入丢失。
 */
public class MemoryCache implements Cache {

    /** 单个缓存条目及其过期时刻与写入序号。 */
    private record Entry(String value, Instant expiresAt, long seq) {}

    /** 缓存容量上限。 */
    private final int maxEntries;
    /** 默认有效期秒数，0 表示永不过期。 */
    private final long defaultTtlSecs;
    /** 受锁保护的条目表。 */
    private final Map<String, Entry> entries = new HashMap<>();
    /** 写入序号，用于淘汰最旧条目。 */
    private long nextSeq;

    /**
     * 构造内存缓存。
     *
     * @param maxEntries 最大条目数，小于 1 时按 1 处理
     * @param defaultTtlSecs 默认有效期秒数，0 表示永不过期
     */
    public MemoryCache(int maxEntries, long defaultTtlSecs) {
        this.maxEntries = Math.max(1, maxEntries);
        this.defaultTtlSecs = Math.max(0, defaultTtlSecs);
    }

    /** 惰性清理已过期条目，避免每次读取额外扫描之外的后台清理任务。 */
    private void purgeExpired() {
        Instant now = Instant.now();
        entries.entrySet().removeIf(item -> {
            Instant exp = item.getValue().expiresAt();
            return exp != null && !exp.isAfter(now);
        });
    }

    /**
     * 按参数与默认 TTL 规则计算绝对过期时刻。
     *
     * @param ttlSecs 显式有效期秒数
     * @return 绝对过期时刻，null 表示永不过期
     */
    private Instant expiry(long ttlSecs) {
        long effective = ttlSecs == 0 ? defaultTtlSecs : ttlSecs;
        return effective <= 0 ? null : Instant.now().plus(Duration.ofSeconds(effective));
    }

    /** 超出容量时淘汰写入序号最小的条目。 */
    private void evictOldest() {
        while (entries.size() >= maxEntries && !entries.isEmpty()) {
            String oldest = null;
            long minSeq = Long.MAX_VALUE;
            for (Map.Entry<String, Entry> item : entries.entrySet()) {
                if (item.getValue().seq() < minSeq) {
                    minSeq = item.getValue().seq();
                    oldest = item.getKey();
                }
            }
            if (oldest == null) {
                break;
            }
            entries.remove(oldest);
        }
    }

    /** 读取键值；过期条目会被立即移除。 */
    @Override
    public synchronized Optional<String> get(String key) {
        purgeExpired();
        Entry entry = entries.get(key);
        return entry == null ? Optional.empty() : Optional.of(entry.value());
    }

    /** 写入键值；已存在键更新序号，新键在容量满时淘汰最旧条目。 */
    @Override
    public synchronized void set(String key, String value, long ttlSecs) {
        purgeExpired();
        Instant exp = expiry(ttlSecs);
        if (!entries.containsKey(key)) {
            evictOldest();
        }
        entries.put(key, new Entry(value, exp, ++nextSeq));
    }

    /** 删除指定键。 */
    @Override
    public synchronized void delete(String key) {
        entries.remove(key);
    }

    /** 原子递增；已存在条目保留原有过期时间。 */
    @Override
    public synchronized long incr(String key, long ttlSecs) {
        purgeExpired();
        Entry current = entries.get(key);
        long base = 0;
        Instant exp = expiry(ttlSecs);
        if (current != null) {
            try {
                base = Long.parseLong(current.value());
            } catch (NumberFormatException ignored) {
                base = 0;
            }
            exp = current.expiresAt();
        } else {
            evictOldest();
        }
        long updated = base + 1;
        entries.put(key, new Entry(Long.toString(updated), exp, ++nextSeq));
        return updated;
    }

    /** 返回本地缓存健康状态。 */
    @Override
    public InfraHealth health() {
        return new InfraHealth("memory", true, "运行正常");
    }
}
