package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.FieldType;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.db.dialect.Dialect;
import com.rabbitc.ims.db.query.ModelRegistry;
import com.rabbitc.ims.db.query.Query;

import java.util.List;
import java.util.Map;

/**
 * 应用层关联完整性校验：在 MySQL 不建外键与级联删除时替代物理约束。
 *
 * <p>所有探测语句均由 {@link ModelMeta} 驱动并经当前方言映射生成，业务值全部参数绑定；
 * 校验在写入或删除前执行，失败时返回与原有外键冲突一致的中文业务提示，避免产生悬空引用。
 */
public final class IntegrityGuard {

    /** 工具类不允许实例化。 */
    private IntegrityGuard() {}

    /**
     * 判断指定方言是否需要应用层替代外键校验。
     *
     * @param dialect 当前数据库方言
     * @return MySQL 返回 true，其余方言保持原有物理约束与钩子行为
     */
    public static boolean needsAppIntegrity(Dialect dialect) {
        return dialect == Dialect.MYSQL;
    }

    /**
     * 写入前校验关联字段指向的目标记录是否存在。
     *
     * <p>仅检查 {@code ASSOCIATION_ID} 且声明 {@code byModel} 的非空字段；空值交由字段自身的
     * 非空规则处理，未登记的目标模型直接跳过。
     *
     * @param db 数据库执行器
     * @param meta 当前模型元数据
     * @param row 业务字段名 → 值
     * @param registry 模型注册表
     */
    public static void ensureAssociationsExist(DbExecutor db, ModelMeta meta,
                                               Map<String, Object> row, ModelRegistry registry) {
        if (row == null || meta == null || registry == null) {
            return;
        }
        // ---- 逐字段解析关联目标并探测主键是否存在 ----
        for (FieldDef field : meta.fields) {
            if (field.ty != FieldType.ASSOCIATION_ID || field.byModel == null) {
                continue;
            }
            Object raw = row.get(field.name);
            if (raw == null || raw.toString().isBlank()) {
                continue;
            }
            ModelMeta target = registry.get(field.byModel);
            if (target == null) {
                continue;
            }
            Query query = Query.withDialect(target, db.dialect())
                    .whereEq(target.idColumn(), raw.toString());
            query.limit = 1L;
            if (db.count(query) == 0) {
                throw missingReference();
            }
        }
    }

    /**
     * 删除前校验记录未被其他模型的关联字段引用。
     *
     * <p>扫描全部登记模型中指向 {@code owner.key} 的 {@code ASSOCIATION_ID} 字段，命中任意
     * 非空引用即拒绝删除；模型钩子负责的关联表清理仍在删除流程中执行。
     *
     * @param db 数据库执行器
     * @param owner 待删除记录所属模型元数据
     * @param id 待删除记录主键
     * @param registry 模型注册表
     */
    public static void ensureNoIncomingReferences(DbExecutor db, ModelMeta owner,
                                                  String id, ModelRegistry registry) {
        if (owner == null || id == null || registry == null) {
            return;
        }
        // ---- 扫描反向关联字段 ----
        List<ModelMeta> all = registry.all();
        for (ModelMeta meta : all) {
            for (FieldDef field : meta.fields) {
                if (field.ty != FieldType.ASSOCIATION_ID
                        || !owner.key.equals(field.byModel)) {
                    continue;
                }
                Query query = Query.withDialect(meta, db.dialect())
                        .whereEq(field.name, id);
                query.limit = 1L;
                if (db.count(query) > 0) {
                    throw missingReference();
                }
            }
        }
    }

    /** 构造与数据库外键冲突一致的中文业务提示。 */
    private static ApiError missingReference() {
        return ApiError.badRequest("关联数据不存在或仍被引用");
    }
}
