package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.util.Redact;
import com.rabbitc.ims.core.model.PageResult;
import com.rabbitc.ims.db.dialect.Dialect;
import com.rabbitc.ims.db.dialect.DialectManager;
import com.rabbitc.ims.db.dialect.MySqlPolicy;
import com.rabbitc.ims.db.dialect.SqlDialect;
import com.rabbitc.ims.db.mapper.GenericMapper;
import com.rabbitc.ims.db.mapper.MySqlGenericMapper;
import com.rabbitc.ims.db.mapper.PostgresGenericMapper;
import com.rabbitc.ims.db.mapper.SqliteGenericMapper;
import com.rabbitc.ims.db.query.Query;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 三方言通用 Mapper 的统一执行入口：按当前方言选择对应实现，并负责主键生成、分页计算与列名还原。
 *
 * <p>所有 SQL 参数必须由 {@link Query} 的元数据白名单辅助方法构造，调用方不得直接传入未校验的标识符；
 * 业务值一律走预编译参数绑定。写操作由上层服务包在短事务内，审计与实体共用同一事务句柄。
 */
@Component
public class DbExecutor {

    /** 默认分页条数。 */
    public static final long DEFAULT_PAGE_SIZE = 20;
    /** 单页条数上限，防止一次拉取过多数据。 */
    public static final long MAX_PAGE_SIZE = 200;
    /** 当前事务长耗时监听标记，避免同一事务重复注册。 */
    private static final Object SLOW_TX_KEY = new Object();
    /** 内部日志器，仅输出非敏感耗时摘要。 */
    private static final Logger LOG = LoggerFactory.getLogger(DbExecutor.class);

    /** PostgreSQL 通用 Mapper。 */
    private final PostgresGenericMapper postgresMapper;
    /** MySQL 通用 Mapper。 */
    private final MySqlGenericMapper mysqlMapper;
    /** SQLite 通用 Mapper。 */
    private final SqliteGenericMapper sqliteMapper;
    /** 当前方言。 */
    private final Dialect dialect;

    /**
     * 按当前方言构造执行器；三个 Mapper 均由 Spring 注入，按方言分派。
     *
     * @param postgresMapper PostgreSQL 通用 Mapper
     * @param mysqlMapper MySQL 通用 Mapper
     * @param sqliteMapper SQLite 通用 Mapper
     * @param dialect 当前配置的方言
     */
    public DbExecutor(PostgresGenericMapper postgresMapper, MySqlGenericMapper mysqlMapper,
                      SqliteGenericMapper sqliteMapper, Dialect dialect) {
        this.postgresMapper = postgresMapper;
        this.mysqlMapper = mysqlMapper;
        this.sqliteMapper = sqliteMapper;
        this.dialect = dialect;
    }

    /** 返回当前方言。 */
    public Dialect dialect() {
        return dialect;
    }

    /** 返回当前方言的语法实现。 */
    public SqlDialect sqlDialect() {
        return DialectManager.implFor(dialect);
    }

    /** 返回当前方言对应的通用 Mapper。 */
    public GenericMapper mapper() {
        return switch (dialect) {
            case MYSQL -> mysqlMapper;
            case SQLITE -> sqliteMapper;
            case POSTGRES -> postgresMapper;
        };
    }

    /**
     * 将查询方言对齐到当前执行器，并生成通用映射参数。
     *
     * <p>调用方常用 {@code Query.of} 以默认方言构造条件，执行前统一重设方言，
     * 保证标识符转义与映射文件一致，避免默认引号泄漏到其他数据库。
     *
     * @param query 查询对象
     * @return 通用映射所需参数
     */
    private Map<String, Object> alignedParams(Query query) {
        query.setDialect(dialect);
        return Query.selectParams(query);
    }

    /** 按条件查询全部匹配行。 */
    public List<Map<String, Object>> selectAll(Query query) {
        return mapper().selectByConditions(alignedParams(query));
    }

    /** 按条件统计匹配行数。 */
    public long count(Query query) {
        return mapper().countByConditions(alignedParams(query));
    }

    /**
     * 分页查询并计算总页数。
     *
     * @param query 已构造过滤与排序条件的查询
     * @param page 页码，从 1 开始
     * @param size 每页条数，范围 1~200
     * @return 分页结果
     */
    public PageResult page(Query query, long page, long size) {
        long safePage = Math.max(1, page);
        long safeSize = Math.min(MAX_PAGE_SIZE, Math.max(1, size));
        long total = mapper().countByConditions(alignedParams(query));
        query.limit = safeSize;
        query.offset = (safePage - 1) * safeSize;
        List<Map<String, Object>> rows = mapper().selectByConditions(alignedParams(query));
        long pages = total == 0 ? 0 : (total + safeSize - 1) / safeSize;
        return new PageResult(rows, total, safePage, safeSize, pages);
    }

    /** 按主键查询单行，不存在时返回 null。 */
    public Map<String, Object> findById(ModelMeta meta, String id) {
        return mapper().selectOneById(Query.idParams(meta, sqlDialect(), id));
    }

    /**
     * 插入一行；主键缺失时按 UUID v4 文本主键口径自动生成。
     *
     * @param meta 模型元数据
     * @param row 业务字段名 → 值
     * @return 受影响行数
     */
    public int insert(ModelMeta meta, Map<String, Object> row) {
        Map<String, Object> data = new LinkedHashMap<>(row == null ? Map.of() : row);
        String idField = meta.idField().name;
        Object existing = data.get(idField);
        if (existing == null || existing.toString().isBlank()) {
            String generated = Redact.uuidV4();
            data.put(idField, generated);
            // 引擎生成主键后回写调用方映射，便于调用方在同一事务内关联子表与审计记录。
            if (row != null) {
                try {
                    row.put(idField, generated);
                } catch (UnsupportedOperationException ignored) {
                    // 调用方传入不可变映射时仅保留内部副本，不影响插入结果。
                }
            }
        }
        watchSlowTransaction();
        return mapper().insertOne(Query.insertParams(meta, sqlDialect(), data));
    }

    /**
     * 按主键更新一行。
     *
     * @param meta 模型元数据
     * @param id 主键文本
     * @param row 待更新字段
     * @return 受影响行数
     */
    public int update(ModelMeta meta, String id, Map<String, Object> row) {
        watchSlowTransaction();
        return mapper().updateOneById(Query.updateParams(meta, sqlDialect(), id, row));
    }

    /**
     * 按主键删除一行。
     *
     * @param meta 模型元数据
     * @param id 主键文本
     * @return 受影响行数
     */
    public int delete(ModelMeta meta, String id) {
        watchSlowTransaction();
        return mapper().deleteOneById(Query.idParams(meta, sqlDialect(), id));
    }

    /**
     * 插入或按主键冲突更新一行。
     *
     * @param meta 模型元数据
     * @param row 业务字段名 → 值，必须包含主键
     * @return 受影响行数
     */
    public int upsert(ModelMeta meta, Map<String, Object> row) {
        Map<String, Object> data = new LinkedHashMap<>(row == null ? Map.of() : row);
        String idField = meta.idField().name;
        Object existing = data.get(idField);
        if (existing == null || existing.toString().isBlank()) {
            data.put(idField, Redact.uuidV4());
        }
        watchSlowTransaction();
        return mapper().upsertOne(Query.upsertParams(meta, sqlDialect(), data));
    }

    /**
     * 在 MySQL 写事务上注册一次性耗时监听，事务超过阈值时记录内部告警。
     *
     * <p>仅依赖 Spring 事务同步机制，不改变事务边界；非 Spring 事务或 PostgreSQL/SQLite 下直接返回。
     */
    private void watchSlowTransaction() {
        if (dialect != Dialect.MYSQL
                || !TransactionSynchronizationManager.isSynchronizationActive()
                || TransactionSynchronizationManager.hasResource(SLOW_TX_KEY)) {
            return;
        }
        long started = System.nanoTime();
        TransactionSynchronizationManager.bindResource(SLOW_TX_KEY, started);
        TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
            @Override
            public void afterCompletion(int status) {
                TransactionSynchronizationManager.unbindResourceIfPossible(SLOW_TX_KEY);
                long elapsedMs = (System.nanoTime() - started) / 1_000_000L;
                if (elapsedMs > MySqlPolicy.SLOW_TX_WARN_MS) {
                    LOG.warn("数据库写入耗时较长，请检查是否存在长事务：{} ms", elapsedMs);
                }
            }
        });
    }

    /**
     * 查询单行，不存在时抛出 404 业务错误。
     *
     * @param meta 模型元数据
     * @param id 主键文本
     * @return 行数据
     */
    public Map<String, Object> requireRow(ModelMeta meta, String id) {
        Map<String, Object> row = findById(meta, id);
        if (row == null) {
            throw ApiError.notFound("记录不存在或已删除");
        }
        return row;
    }

    /**
     * 把通用 Mapper 返回的 {@code t_<列名>} 别名行还原为业务字段名行。
     *
     * <p>大小写不敏感匹配，兼容 PostgreSQL 别名折叠小写与 MySQL/SQLite 保留原样的差异；
     * 认证、权限与通用 CRUD 共用本方法，避免业务代码直接触碰物理列名。
     *
     * @param meta 模型元数据
     * @param raw 数据库原始行
     * @return 业务字段名 → 值
     */
    public Map<String, Object> toBusinessRow(ModelMeta meta, Map<String, Object> raw) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (raw == null || meta == null) {
            return out;
        }
        Map<String, Object> lookup = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : raw.entrySet()) {
            if (entry.getKey() != null) {
                lookup.put(entry.getKey().toLowerCase(java.util.Locale.ROOT), entry.getValue());
            }
        }
        for (com.rabbitc.ims.common.meta.FieldDef field : meta.fields) {
            Object value = lookup.get(("t_" + field.column).toLowerCase(java.util.Locale.ROOT));
            if (value == null) {
                value = lookup.get(field.column.toLowerCase(java.util.Locale.ROOT));
            }
            if (value != null) {
                out.put(field.name, value);
            }
        }
        return out;
    }
}
