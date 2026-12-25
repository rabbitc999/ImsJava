package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.FieldType;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.OperatorType;
import com.rabbitc.ims.common.meta.RustType;
import com.rabbitc.ims.common.meta.SortType;
import com.rabbitc.ims.common.util.Redact;
import com.rabbitc.ims.core.model.PageResult;
import com.rabbitc.ims.db.query.ModelRegistry;
import com.rabbitc.ims.db.query.Query;
import com.rabbitc.ims.security.DataScope;
import com.rabbitc.ims.security.PermissionSnapshot;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 通用增删改查服务：权限、数据范围、字段校验、行级可见性、写事务与审计的唯一入口。
 *
 * <p>列表通过 {@link #applyScope} 生成 SQL 过滤条件，单条通过 {@code visibleRow} 做内存校验，
 * 两处口径严格同步；所有标识符由 {@link ModelMeta} 白名单校验，业务值一律参数绑定。
 */
@Service
public class CrudService {

    /** 不参与字段筛选的系统查询参数。 */
    private static final Set<String> SYSTEM_PARAMS = Set.of(
        "page", "size", "kw", "sort", "order", "from", "to", "department", "template", "format"
    );

    /** 模型注册表。 */
    private final ModelRegistry registry;
    /** 元数据服务，负责权限判定。 */
    private final MetaService metaService;
    /** 数据库执行器。 */
    private final DbExecutor db;

    /**
     * 构造通用 CRUD 服务。
     *
     * @param registry 模型注册表
     * @param metaService 元数据服务
     * @param db 数据库执行器
     */
    public CrudService(ModelRegistry registry, MetaService metaService, DbExecutor db) {
        this.registry = registry;
        this.metaService = metaService;
        this.db = db;
    }

    /** 返回模型注册表，供专用业务服务读取内部表元数据。 */
    public ModelRegistry registry() {
        return registry;
    }

    /** 返回数据库执行器，供专用业务服务在权限校验后复用。 */
    public DbExecutor db() {
        return db;
    }

    /**
     * 分页查询，应用数据范围、关键字、字段筛选与排序。
     *
     * @param user 当前用户权限快照
     * @param key 模型 key
     * @param params 查询参数
     * @return 分页结果
     */
    public PageResult page(PermissionSnapshot user, String key, Map<String, String> params) {
        ModelMeta meta = requireView(user, key);
        Query query = buildQuery(user, meta, params);
        long pageNum = number(params.get("page"), 1, 1, Long.MAX_VALUE);
        long size = number(params.get("size"), DbExecutor.DEFAULT_PAGE_SIZE, 1, DbExecutor.MAX_PAGE_SIZE);
        PageResult raw = db.page(query, pageNum, size);
        List<Map<String, Object>> rows = new ArrayList<>(raw.rows().size());
        for (Map<String, Object> row : raw.rows()) {
            rows.add(toRow(user, meta, row));
        }
        return new PageResult(rows, raw.total(), raw.page(), raw.size(), raw.pages());
    }

    /** 当前用户可见行数，无查看权限返回 0。 */
    public long count(PermissionSnapshot user, String key) {
        ModelMeta meta = registry.require(key);
        if (!metaService.canView(user, meta, key)) {
            return 0;
        }
        Query query = Query.of(meta);
        applyScope(user, meta, query);
        return db.count(query);
    }

    /**
     * 按主键读取单行，超出数据范围返回 403。
     *
     * @param user 当前用户权限快照
     * @param key 模型 key
     * @param id 主键文本
     * @return 业务字段名 → 值
     */
    public Map<String, Object> get(PermissionSnapshot user, String key, String id) {
        ModelMeta meta = requireView(user, key);
        Map<String, Object> row = db.requireRow(meta, id);
        checkVisibleRow(user, meta, row);
        return toRow(user, meta, row);
    }

    /**
     * 新增记录，事务内完成字段校验、主键生成与审计。
     *
     * @param user 当前用户权限快照
     * @param key 模型 key
     * @param body 业务字段名 → 值
     * @return 新增后的记录
     */
    @Transactional
    public Map<String, Object> create(PermissionSnapshot user, String key, Map<String, Object> body) {
        ModelMeta meta = requireEdit(user, key);
        Map<String, Object> data = validateAndConvert(meta, body, true);
        if (data.get(meta.idField().name) == null) {
            data.put(meta.idField().name, Redact.uuidV4());
        }
        // ---- MySQL 无外键时先做应用层关联存在性校验 ----
        if (IntegrityGuard.needsAppIntegrity(db.dialect())) {
            IntegrityGuard.ensureAssociationsExist(db, meta, data, registry);
        }
        db.insert(meta, data);
        Map<String, Object> row = db.requireRow(meta, String.valueOf(data.get(meta.idField().name)));
        audit(user, "CREATE", meta, String.valueOf(data.get(meta.idField().name)));
        return toRow(user, meta, row);
    }

    /**
     * 更新记录，校验字段权限与数据范围后在同一事务内写审计。
     *
     * @param user 当前用户权限快照
     * @param key 模型 key
     * @param id 主键文本
     * @param body 待更新业务字段
     * @return 更新后的记录
     */
    @Transactional
    public Map<String, Object> update(PermissionSnapshot user, String key, String id, Map<String, Object> body) {
        ModelMeta meta = requireEdit(user, key);
        Map<String, Object> existing = db.requireRow(meta, id);
        checkVisibleRow(user, meta, existing);
        Map<String, Object> data = validateAndConvert(meta, body, false);
        // ---- MySQL 无外键时先做应用层关联存在性校验 ----
        if (IntegrityGuard.needsAppIntegrity(db.dialect())) {
            IntegrityGuard.ensureAssociationsExist(db, meta, data, registry);
        }
        db.update(meta, id, data);
        Map<String, Object> row = db.requireRow(meta, id);
        audit(user, "UPDATE", meta, id);
        return toRow(user, meta, row);
    }

    /**
     * 删除单条记录，校验删除权限与行可见性后在同一事务内写审计。
     *
     * @param user 当前用户权限快照
     * @param key 模型 key
     * @param id 主键文本
     */
    @Transactional
    public void delete(PermissionSnapshot user, String key, String id) {
        ModelMeta meta = requireDelete(user, key);
        Map<String, Object> row = db.requireRow(meta, id);
        checkVisibleRow(user, meta, row);
        // ---- MySQL 无外键与级联删除时先校验反向引用 ----
        if (IntegrityGuard.needsAppIntegrity(db.dialect())) {
            IntegrityGuard.ensureNoIncomingReferences(db, meta, id, registry);
        }
        db.delete(meta, id);
        audit(user, "DELETE", meta, id);
    }

    /**
     * 批量删除记录，每条均校验权限与行可见性。
     *
     * @param user 当前用户权限快照
     * @param key 模型 key
     * @param ids 主键列表
     * @return 实际删除条数
     */
    @Transactional
    public int deleteBatch(PermissionSnapshot user, String key, List<String> ids) {
        ModelMeta meta = requireDelete(user, key);
        int deleted = 0;
        if (ids == null) {
            return 0;
        }
        for (String id : ids) {
            if (id == null || id.isBlank()) {
                continue;
            }
            Map<String, Object> row = db.findById(meta, id);
            if (row == null || !user.visibleRow(meta, row)) {
                continue;
            }
            db.delete(meta, id);
            audit(user, "DELETE", meta, id);
            deleted++;
        }
        return deleted;
    }

    // ---- 查询组装 ----

    /** 组装列表查询，与导出复用同一套过滤与范围口径。 */
    public Query buildQuery(PermissionSnapshot user, ModelMeta meta, Map<String, String> params) {
        Query query = Query.of(meta);
        applyScope(user, meta, query);
        applyFilters(meta, query, params);
        applyKeyword(meta, query, params.get("kw"));
        applySort(user, meta, query, params.get("sort"), params.get("order"));
        return query;
    }

    /** 按角色数据范围与模型字段声明生成 SQL 条件，与 visibleRow 保持同步。 */
    private void applyScope(PermissionSnapshot user, ModelMeta meta, Query query) {
        if (user.dataScope() == DataScope.ALL || user.isAdminLevel()) {
            return;
        }
        if (user.dataScope() == DataScope.DEPT && meta.field("deptId") != null) {
            query.whereEq("deptId", user.deptId() == null ? "" : user.deptId());
        } else if (user.dataScope() == DataScope.SELF && meta.field("createBy") != null) {
            query.whereEq("createBy", user.uid());
        }
    }

    /** 按查询参数中的可见字段与 op_ 前缀操作符生成筛选条件。 */
    private void applyFilters(ModelMeta meta, Query query, Map<String, String> params) {
        if (params == null) {
            return;
        }
        for (Map.Entry<String, String> entry : params.entrySet()) {
            String name = entry.getKey();
            if (SYSTEM_PARAMS.contains(name) || name.startsWith("op_") || entry.getValue() == null) {
                continue;
            }
            FieldDef field = meta.resolve(name);
            if (field == null || !field.visible || !field.isColumn()) {
                continue;
            }
            OperatorType op = OperatorType.parse(params.get("op_" + name));
            if (!op.needsValue() || entry.getValue().isEmpty()) {
                continue;
            }
            query.whereValue(field.name, op, entry.getValue().trim());
        }
    }

    /** 关键字命中上界，与 Rust 侧两段式搜索口径一致。 */
    private static final long KEYWORD_LIMIT = 2000;

    /**
     * 关键字模糊匹配可见文本列：先逐列查命中主键，再以 IN 过滤主查询，
     * 避免把多列 OR 条件拆成 AND；所有值均走参数绑定。
     */
    private void applyKeyword(ModelMeta meta, Query query, String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return;
        }
        // ---- 逐文本列探测命中主键 ----
        String value = keyword.trim();
        String idAlias = ("t_" + meta.idColumn()).toLowerCase(Locale.ROOT);
        java.util.LinkedHashSet<String> ids = new java.util.LinkedHashSet<>();
        for (FieldDef field : meta.columnFields()) {
            if (field.ty != FieldType.STRING || !field.visible) {
                continue;
            }
            Query probe = Query.of(meta);
            probe.whereValue(field.name, OperatorType.LIKE, value);
            probe.limit = KEYWORD_LIMIT;
            for (Map<String, Object> row : db.selectAll(probe)) {
                Object raw = row.get(idAlias);
                if (raw == null) {
                    for (Map.Entry<String, Object> e : row.entrySet()) {
                        if (e.getKey().toLowerCase(Locale.ROOT).equals(idAlias)) {
                            raw = e.getValue();
                            break;
                        }
                    }
                }
                if (raw != null && !raw.toString().isBlank()) {
                    ids.add(raw.toString());
                }
                if (ids.size() >= KEYWORD_LIMIT) {
                    break;
                }
            }
            if (ids.size() >= KEYWORD_LIMIT) {
                break;
            }
        }
        // ---- 按主键集合收紧查询 ----
        // 无命中时写入不可能匹配的主键哨兵，保证结果为空而不是返回全表
        query.inValues(meta.idField().name, ids.isEmpty() ? List.of("") : ids);
    }

    /** 排序字段必须来自元数据白名单，方向只接受 ASC / DESC。 */
    private void applySort(PermissionSnapshot user, ModelMeta meta, Query query, String sort, String order) {
        String name = sort == null || sort.isBlank() ? meta.idField().name : sort;
        FieldDef field = meta.resolve(name);
        if (field == null || !canReadField(user, field)) {
            field = meta.idField();
        }
        query.orderBy(field.name, SortType.parse(order) == SortType.DESC);
    }

    // ---- 权限与校验 ----

    /** 校验模型查看权限并返回元数据。 */
    private ModelMeta requireView(PermissionSnapshot user, String key) {
        ModelMeta meta = registry.require(key);
        if (!metaService.canView(user, meta, key)) {
            throw ApiError.forbidden("没有查看「" + meta.name + "」的权限");
        }
        return meta;
    }

    /** 校验模型编辑权限并返回元数据。 */
    private ModelMeta requireEdit(PermissionSnapshot user, String key) {
        ModelMeta meta = registry.require(key);
        if (!metaService.canEdit(user, meta, key)) {
            throw ApiError.forbidden("没有编辑「" + meta.name + "」的权限");
        }
        return meta;
    }

    /** 校验模型删除权限并返回元数据。 */
    private ModelMeta requireDelete(PermissionSnapshot user, String key) {
        ModelMeta meta = registry.require(key);
        if (!metaService.canDelete(user, meta, key)) {
            throw ApiError.forbidden("没有删除「" + meta.name + "」的权限");
        }
        return meta;
    }

    /** 校验单行可见性，越权时拒绝访问。 */
    private void checkVisibleRow(PermissionSnapshot user, ModelMeta meta, Map<String, Object> row) {
        if (!user.visibleRow(meta, row)) {
            throw ApiError.forbidden("无权查看该记录");
        }
    }

    /** 字段级可读判定。 */
    private boolean canReadField(PermissionSnapshot user, FieldDef field) {
        return metaService.canReadField(user, field);
    }

    /**
     * 校验输入字段并按承载类型转换；仅接受元数据声明的列。
     *
     * @param meta 模型元数据
     * @param body 请求体
     * @param create 是否为新增，新增时校验必填项
     * @return 物理列对应的合法值集合（键为业务字段名）
     */
    private Map<String, Object> validateAndConvert(ModelMeta meta, Map<String, Object> body, boolean create) {
        Map<String, Object> out = new LinkedHashMap<>();
        if (body == null) {
            body = Map.of();
        }
        for (FieldDef field : meta.columnFields()) {
            if (field.ty == FieldType.MODEL_ID || field.fixed) {
                continue;
            }
            Object raw = body.get(field.name);
            boolean missing = raw == null || (raw instanceof String s && s.isBlank());
            if (missing) {
                if (create && field.validator.notNull) {
                    throw ApiError.badRequest(
                        field.validator.notNullMsg == null ? "字段「" + field.text + "」不能为空" : field.validator.notNullMsg
                    );
                }
                continue;
            }
            Object value = convert(field.rust, raw, field.text);
            validate(field, value);
            out.put(field.name, value);
        }
        return out;
    }

    /** 按承载类型转换请求值，转换失败转为中文业务提示。 */
    private Object convert(RustType rust, Object raw, String label) {
        try {
            String text = String.valueOf(raw).trim();
            return switch (rust) {
                case INT -> Integer.parseInt(text);
                case LONG -> Long.parseLong(text);
                case DECIMAL -> new BigDecimal(text);
                case BOOL -> Boolean.parseBoolean(text) || "1".equals(text);
                default -> String.valueOf(raw);
            };
        } catch (RuntimeException e) {
            throw ApiError.badRequest("字段「" + label + "」格式不正确");
        }
    }

    /** 执行长度、范围与正则校验。 */
    private void validate(FieldDef field, Object value) {
        String text = String.valueOf(value);
        int max = field.maxLength();
        if (max > 0 && text.length() > max) {
            throw ApiError.badRequest(
                field.validator.lengthMsg == null ? "字段「" + field.text + "」内容过长" : field.validator.lengthMsg
            );
        }
        if (value instanceof Number n) {
            double num = n.doubleValue();
            if (field.validator.min > 0 && num < field.validator.min || field.validator.max > 0 && num > field.validator.max) {
                throw ApiError.badRequest(
                    field.validator.lengthMsg == null ? "字段「" + field.text + "」超出允许范围" : field.validator.lengthMsg
                );
            }
        }
        if (field.validator.pattern != null && !field.validator.pattern.isBlank()
                && !text.matches(field.validator.pattern)) {
            throw ApiError.badRequest(
                field.validator.patternMsg == null ? "字段「" + field.text + "」格式不正确" : field.validator.patternMsg
            );
        }
    }

    /** 把数据库物理列名行还原为业务字段名行，并剔除当前用户不可读字段。 */
    public Map<String, Object> toRow(PermissionSnapshot user, ModelMeta meta, Map<String, Object> raw) {
        Map<String, Object> business = db.toBusinessRow(meta, raw);
        Map<String, Object> out = new LinkedHashMap<>();
        for (FieldDef field : meta.fields) {
            if (canReadField(user, field) && business.containsKey(field.name)) {
                out.put(field.name, business.get(field.name));
            }
        }
        return out;
    }

    /** 记录操作审计；同一事务内提交，审计表缺失时降级为告警日志而不回滚业务。 */
    private void audit(PermissionSnapshot user, String action, ModelMeta meta, String id) {
        ModelMeta auditMeta = registry.get("auditLog");
        if (auditMeta == null) {
            return;
        }
        try {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("action", action);
            row.put("model", meta.name);
            row.put("targetId", id);
            row.put("actorId", user.uid());
            row.put("detail", "通过通用数据入口执行 " + action);
            db.insert(auditMeta, row);
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(CrudService.class)
                .warn("审计写入失败，已降级跳过：{}", Redact.redact(e.getMessage()));
        }
    }

    /** 解析数值参数并限制上下界，非法值按默认值兜底。 */
    private static long number(String raw, long fallback, long min, long max) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Math.min(max, Math.max(min, Long.parseLong(raw.trim())));
        } catch (NumberFormatException e) {
            return fallback;
        }
    }
}
