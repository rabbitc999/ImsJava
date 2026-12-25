package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.FieldType;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.ModelPermission;
import com.rabbitc.ims.common.meta.OperatorType;
import com.rabbitc.ims.common.meta.RustType;
import com.rabbitc.ims.common.meta.SortType;
import com.rabbitc.ims.common.util.Redact;
import com.rabbitc.ims.core.model.PageResult;
import com.rabbitc.ims.db.query.ModelRegistry;
import com.rabbitc.ims.db.query.Query;
import com.rabbitc.ims.security.PortalTokenService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 用户侧通用数据服务：在通用查询与写入前强制注入归属条件，防止跨账号越权。
 *
 * <p>列表通过 {@link #applyScope} 生成强制参数化过滤条件，单条与写操作通过
 * {@link #visibleRow} 做内存归属比较，两处口径严格同步；所有表名与列名均来自
 * {@link ModelMeta}，请求参数只作为值绑定，排序与筛选字段走元数据白名单。
 */
@Service
public class PortalCrudService {

    /** 不参与字段筛选的系统查询参数。 */
    private static final Set<String> SYSTEM_PARAMS = Set.of(
        "page", "size", "kw", "sort", "order", "from", "to", "department", "template", "format"
    );
    /** 关键字命中上界，与通用 CRUD 口径一致。 */
    private static final long KEYWORD_LIMIT = 2000;

    /** 模型注册表。 */
    private final ModelRegistry registry;
    /** 数据库执行器。 */
    private final DbExecutor db;

    /**
     * 构造用户侧通用数据服务。
     *
     * @param registry 模型注册表
     * @param db 数据库执行器
     */
    public PortalCrudService(ModelRegistry registry, DbExecutor db) {
        this.registry = registry;
        this.db = db;
    }

    /**
     * 分页查询当前账号归属范围内的数据。
     *
     * @param user 当前用户侧身份快照
     * @param key 模型 key
     * @param params 查询参数
     * @return 分页结果，行内仅包含可读字段
     */
    public PageResult page(PortalAuthService.PortalUser user, String key, Map<String, String> params) {
        ModelMeta meta = requireModel(user, key);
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

    /**
     * 按主键读取单条归属内的数据，越权返回 403。
     *
     * @param user 当前用户侧身份快照
     * @param key 模型 key
     * @param id 主键文本
     * @return 业务字段名 → 值
     */
    public Map<String, Object> get(PortalAuthService.PortalUser user, String key, String id) {
        ModelMeta meta = requireModel(user, key);
        Map<String, Object> row = db.requireRow(meta, id);
        if (!visibleRow(user, meta, row)) {
            throw ApiError.forbidden("无权查看该记录");
        }
        return toRow(user, meta, row);
    }

    /**
     * 新增记录并强制写入当前账号归属字段，客户端无法伪造归属。
     *
     * @param user 当前用户侧身份快照
     * @param key 模型 key
     * @param body 请求体
     * @return 新增后的记录
     */
    @Transactional
    public Map<String, Object> create(PortalAuthService.PortalUser user, String key, Map<String, Object> body) {
        ModelMeta meta = requireModel(user, key);
        String scopeField = requireScopeField(meta, user);
        Map<String, Object> data = validateAndConvert(meta, user, body, true);
        data.put(scopeField, ownerValue(user, scopeField));
        if (data.get(meta.idField().name) == null) {
            data.put(meta.idField().name, Redact.uuidV4());
        }
        db.insert(meta, data);
        String id = String.valueOf(data.get(meta.idField().name));
        Map<String, Object> row = db.requireRow(meta, id);
        audit(user, "CREATE", meta, id);
        return toRow(user, meta, row);
    }

    /**
     * 更新归属内的记录，归属字段不接受修改。
     *
     * @param user 当前用户侧身份快照
     * @param key 模型 key
     * @param id 主键文本
     * @param body 待更新字段
     * @return 更新后的记录
     */
    @Transactional
    public Map<String, Object> update(PortalAuthService.PortalUser user, String key, String id,
                                      Map<String, Object> body) {
        ModelMeta meta = requireModel(user, key);
        String scopeField = requireScopeField(meta, user);
        Map<String, Object> existing = db.requireRow(meta, id);
        if (!visibleRow(user, meta, existing)) {
            throw ApiError.forbidden("无权修改该记录");
        }
        Map<String, Object> data = validateAndConvert(meta, user, body, false);
        data.remove(scopeField);
        if (!data.isEmpty()) {
            db.update(meta, id, data);
        }
        Map<String, Object> row = db.requireRow(meta, id);
        audit(user, "UPDATE", meta, id);
        return toRow(user, meta, row);
    }

    /**
     * 删除归属内的单条记录。
     *
     * @param user 当前用户侧身份快照
     * @param key 模型 key
     * @param id 主键文本
     */
    @Transactional
    public void delete(PortalAuthService.PortalUser user, String key, String id) {
        ModelMeta meta = requireModel(user, key);
        Map<String, Object> row = db.requireRow(meta, id);
        if (!visibleRow(user, meta, row)) {
            throw ApiError.forbidden("无权删除该记录");
        }
        db.delete(meta, id);
        audit(user, "DELETE", meta, id);
    }

    /**
     * 批量删除归属内的记录，逐条校验归属条件。
     *
     * @param user 当前用户侧身份快照
     * @param key 模型 key
     * @param ids 主键列表
     * @return 实际删除条数
     */
    @Transactional
    public int deleteBatch(PortalAuthService.PortalUser user, String key, List<String> ids) {
        ModelMeta meta = requireModel(user, key);
        if (ids == null) {
            return 0;
        }
        int deleted = 0;
        for (String id : ids) {
            if (id == null || id.isBlank()) {
                continue;
            }
            Map<String, Object> row = db.findById(meta, id);
            if (row == null || !visibleRow(user, meta, row)) {
                continue;
            }
            db.delete(meta, id);
            audit(user, "DELETE", meta, id);
            deleted++;
        }
        return deleted;
    }

    // ---- 归属范围（两处口径严格同步） ----

    /**
     * 组装列表查询，强制注入归属条件，再叠加白名单筛选、关键字与排序。
     *
     * @param user 当前用户侧身份快照
     * @param meta 模型元数据
     * @param params 查询参数
     * @return 已构造归属条件的查询
     */
    public Query buildQuery(PortalAuthService.PortalUser user, ModelMeta meta, Map<String, String> params) {
        Query query = Query.withDialect(meta, db.dialect());
        String scopeField = applyScope(user, meta, query);
        applyFilters(meta, query, params, scopeField);
        applyKeyword(user, meta, query, params == null ? null : params.get("kw"));
        applySort(user, meta, query, params == null ? null : params.get("sort"),
            params == null ? null : params.get("order"));
        return query;
    }

    /**
     * 强制注入归属条件，与 {@link #visibleRow} 严格同步；模型没有归属字段时拒绝访问。
     *
     * @param user 当前用户侧身份快照
     * @param meta 模型元数据
     * @param query 待追加条件的查询
     * @return 实际注入的归属字段名
     */
    public String applyScope(PortalAuthService.PortalUser user, ModelMeta meta, Query query) {
        String field = requireScopeField(meta, user);
        query.whereEq(field, ownerValue(user, field));
        return field;
    }

    /**
     * 单行归属判定，与 {@link #applyScope} 严格同步，防止已知主键越权读写。
     *
     * @param user 当前用户侧身份快照
     * @param meta 模型元数据
     * @param row 原始行数据
     * @return 归属当前账号返回 {@code true}
     */
    public boolean visibleRow(PortalAuthService.PortalUser user, ModelMeta meta, Map<String, Object> row) {
        String field = requireScopeField(meta, user);
        if (row == null) {
            return false;
        }
        Object value = row.get(field);
        String text = value == null ? "" : String.valueOf(value).trim();
        return text.equals(ownerValue(user, field));
    }

    /** 返回当前账号在指定归属字段上的绑定值。 */
    public static String ownerValue(PortalAuthService.PortalUser user, String field) {
        if ("createBy".equals(field)) {
            return user.id();
        }
        return user.profileId().isEmpty() ? user.id() : user.profileId();
    }

    /** 按入口与模型字段声明选择归属字段：优先入口专属字段，其次档案编号，最后创建人。 */
    private static String scopeField(ModelMeta meta, PortalAuthService.PortalUser user) {
        if (PortalTokenService.PORTAL_STUDENT.equals(user.portal())) {
            if (meta.field("studentId") != null) {
                return "studentId";
            }
        } else if (PortalTokenService.PORTAL_TEACHER.equals(user.portal())) {
            if (meta.field("teacherId") != null) {
                return "teacherId";
            }
        }
        if (meta.field("profileId") != null) {
            return "profileId";
        }
        if (meta.field("createBy") != null) {
            return "createBy";
        }
        return null;
    }

    /** 取归属字段，缺失时按最小权限拒绝访问。 */
    private static String requireScopeField(ModelMeta meta, PortalAuthService.PortalUser user) {
        String field = scopeField(meta, user);
        if (field == null) {
            throw ApiError.forbidden("没有访问该模型数据的权限");
        }
        return field;
    }

    // ---- 查询组装 ----

    /** 校验模型可由用户侧通用入口访问。 */
    private ModelMeta requireModel(PortalAuthService.PortalUser user, String key) {
        if (user == null || user.id().isEmpty()) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        ModelMeta meta = registry.require(key);
        requireScopeField(meta, user);
        return meta;
    }

    /** 按查询参数中的可见字段与 op_ 前缀操作符生成筛选条件，排除归属字段避免覆盖强制条件。 */
    private static void applyFilters(ModelMeta meta, Query query, Map<String, String> params, String scopeField) {
        if (params == null) {
            return;
        }
        for (Map.Entry<String, String> entry : params.entrySet()) {
            String name = entry.getKey();
            if (SYSTEM_PARAMS.contains(name) || name.startsWith("op_") || entry.getValue() == null
                || name.equals(scopeField)) {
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

    /** 关键字模糊匹配可见文本列：先查命中主键，再以 IN 过滤主查询。 */
    private void applyKeyword(PortalAuthService.PortalUser user, ModelMeta meta, Query query, String keyword) {
        if (keyword == null || keyword.isBlank()) {
            return;
        }
        String value = keyword.trim();
        LinkedHashSet<String> ids = new LinkedHashSet<>();
        for (FieldDef field : meta.columnFields()) {
            if (field.ty != FieldType.STRING || !canReadField(user, field)) {
                continue;
            }
            Query probe = Query.withDialect(meta, db.dialect());
            applyScope(user, meta, probe);
            probe.whereValue(field.name, OperatorType.LIKE, value);
            probe.limit = KEYWORD_LIMIT;
            for (Map<String, Object> raw : db.selectAll(probe)) {
                Map<String, Object> row = db.toBusinessRow(meta, raw);
                String id = text(row, meta.idField().name);
                if (!id.isEmpty()) {
                    ids.add(id);
                }
                if (ids.size() >= KEYWORD_LIMIT) {
                    break;
                }
            }
            if (ids.size() >= KEYWORD_LIMIT) {
                break;
            }
        }
        query.inValues(meta.idField().name, ids.isEmpty() ? List.of("") : ids);
    }

    /** 排序字段必须来自元数据可读白名单，方向只接受 ASC / DESC。 */
    private static void applySort(PortalAuthService.PortalUser user, ModelMeta meta, Query query,
                                  String sort, String order) {
        String name = sort == null || sort.isBlank() ? meta.idField().name : sort;
        FieldDef field = meta.resolve(name);
        if (field == null || !canReadField(user, field)) {
            field = meta.idField();
        }
        query.orderBy(field.name, SortType.parse(order) == SortType.DESC);
    }

    // ---- 字段校验与行转换 ----

    /** 校验输入字段并按承载类型转换；仅接受元数据声明的可编辑列。 */
    private static Map<String, Object> validateAndConvert(ModelMeta meta, PortalAuthService.PortalUser user,
                                                          Map<String, Object> body, boolean create) {
        Map<String, Object> out = new LinkedHashMap<>();
        Map<String, Object> input = body == null ? Map.of() : body;
        for (FieldDef field : meta.columnFields()) {
            if (field.ty == FieldType.MODEL_ID || field.fixed || !canEditField(user, field)) {
                continue;
            }
            Object raw = input.get(field.name);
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
    private static Object convert(RustType rust, Object raw, String label) {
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
    private static void validate(FieldDef field, Object value) {
        String text = String.valueOf(value);
        int max = field.maxLength();
        if (max > 0 && text.length() > max) {
            throw ApiError.badRequest(
                field.validator.lengthMsg == null ? "字段「" + field.text + "」内容过长" : field.validator.lengthMsg
            );
        }
        if (value instanceof Number n) {
            double num = n.doubleValue();
            if (field.validator.min > 0 && num < field.validator.min
                || field.validator.max > 0 && num > field.validator.max) {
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

    /** 把数据库物理列名行还原为业务字段名行，并剔除当前入口不可读字段。 */
    public Map<String, Object> toRow(PortalAuthService.PortalUser user, ModelMeta meta, Map<String, Object> raw) {
        Map<String, Object> business = db.toBusinessRow(meta, raw);
        Map<String, Object> out = new LinkedHashMap<>();
        for (FieldDef field : meta.fields) {
            if (canReadField(user, field) && business.containsKey(field.name)) {
                out.put(field.name, business.get(field.name));
            }
        }
        return out;
    }

    /** 字段级可读判定：按入口权限等级收敛。 */
    private static boolean canReadField(PortalAuthService.PortalUser user, FieldDef field) {
        int level = PortalTokenService.PORTAL_TEACHER.equals(user.portal())
            ? ModelPermission.TEACHER : ModelPermission.STUDENT;
        return field.visible && ModelPermission.granted(field.lookPerm, level);
    }

    /** 字段级可编辑判定：按入口权限等级收敛。 */
    private static boolean canEditField(PortalAuthService.PortalUser user, FieldDef field) {
        int level = PortalTokenService.PORTAL_TEACHER.equals(user.portal())
            ? ModelPermission.TEACHER : ModelPermission.STUDENT;
        return field.isColumn() && !field.fixed && ModelPermission.granted(field.editPerm, level);
    }

    /** 记录操作审计；审计表缺失或写入失败时降级跳过。 */
    private void audit(PortalAuthService.PortalUser user, String action, ModelMeta meta, String id) {
        ModelMeta auditMeta = registry.get("auditLog");
        if (auditMeta == null) {
            return;
        }
        try {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("actorId", user.id());
            row.put("action", action);
            row.put("model", meta.name);
            row.put("targetId", id);
            row.put("detail", "通过用户侧数据入口执行 " + action);
            db.insert(auditMeta, row);
        } catch (RuntimeException ignored) {
            // 审计写入失败不回滚业务。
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

    /** 读取字符串或数字行字段文本。 */
    private static String text(Map<String, ?> row, String key) {
        Object value = row.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }
}
