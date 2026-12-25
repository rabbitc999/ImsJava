package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.FieldType;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.ModelPermission;
import com.rabbitc.ims.common.meta.RustType;
import com.rabbitc.ims.common.meta.Validator;
import com.rabbitc.ims.db.dialect.Dialect;
import com.rabbitc.ims.db.dialect.SqlDialect;
import com.rabbitc.ims.db.query.ModelRegistry;
import com.rabbitc.ims.db.query.Query;
import com.rabbitc.ims.security.PermissionSnapshot;
import com.rabbitc.ims.security.TokenService;
import org.springframework.stereotype.Service;

import javax.sql.DataSource;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.sql.Connection;
import java.sql.Statement;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

/**
 * 业务轨道公共支撑服务：身份校验、元数据白名单、审计、文件字节读写与成绩口径共用入口。
 *
 * <p>用户侧令牌按入口编号与账号状态逐请求重建，不允许跨端串用；所有 SQL 标识符均来自
 * {@link ModelMeta} 声明，业务值一律参数绑定。对外异常统一转换为中文业务提示。
 */
@Service
public class FileAccessService {

    /** 单次扫描的上限，避免全表无界读取。 */
    public static final long MAX_SCAN = 5000;
    /** 上传文件大小上限：10MB。 */
    public static final long MAX_FILE_SIZE = 10L * 1024 * 1024;
    /** 头像大小上限：5MB。 */
    public static final long MAX_AVATAR_SIZE = 5L * 1024 * 1024;
    /** 单个主观题或说明文本的长度上限。 */
    public static final int MAX_TEXT_LEN = 255;
    /** 单题选项数上限。 */
    public static final int MAX_OPTIONS = 20;
    /** 学生毕业论文分类编码。 */
    public static final String CATEGORY_THESIS = "THESIS";
    /** 教师个人简历分类编码。 */
    public static final String CATEGORY_TEACHER_RESUME = "TEACHER_RESUME";
    /** 统一时间格式，与现网数据口径一致。 */
    public static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 分类文件内部表元数据，按现网声明逐字段翻译，不暴露给通用数据入口。 */
    public static final ModelMeta PORTAL_FILE_META = new ModelMeta(
        "disPortalFile", "用户侧文件", "dis_portal_file", "fa-folder-open", "${fileName}",
        ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, "", "", "",
        List.of(
            portalField("id", "id", "编号", FieldType.MODEL_ID, RustType.STR, 1, true),
            portalField("category", "category", "分类", FieldType.STRING, RustType.STR, 2, true),
            portalField("ownerId", "owner_id", "上传者档案", FieldType.STRING, RustType.STR, 3, true),
            portalField("ownerName", "owner_name", "上传者姓名", FieldType.STRING, RustType.STR, 4, false),
            portalField("paperId", "paper_id", "关联论文", FieldType.STRING, RustType.STR, 5, false),
            portalField("fileId", "file_id", "存储文件", FieldType.STRING, RustType.STR, 6, true),
            portalField("fileName", "file_name", "文件名", FieldType.STRING, RustType.STR, 7, true),
            portalField("contentType", "content_type", "文件类型", FieldType.STRING, RustType.STR, 8, false),
            portalField("fileSize", "file_size", "文件大小", FieldType.NUMBER, RustType.LONG, 9, false),
            portalField("createdAt", "created_at", "上传时间", FieldType.STRING, RustType.STR, 10, true)
        )
    );

    /** 数据库执行器。 */
    private final DbExecutor db;
    /** 模型注册表。 */
    private final ModelRegistry registry;
    /** 管理端认证服务。 */
    private final AuthService auth;
    /** 令牌验签服务。 */
    private final TokenService tokens;
    /** 数据源，仅用于幂等补齐分类文件内部表。 */
    private final DataSource dataSource;

    /**
     * 装配公共支撑服务，并幂等补齐用户侧分类文件内部表。
     *
     * @param db 数据库执行器
     * @param registry 模型注册表
     * @param auth 管理端认证服务
     * @param tokens 令牌服务
     * @param dataSource 数据源
     */
    public FileAccessService(DbExecutor db, ModelRegistry registry, AuthService auth,
                             TokenService tokens, DataSource dataSource) {
        this.db = db;
        this.registry = registry;
        this.auth = auth;
        this.tokens = tokens;
        this.dataSource = dataSource;
        this.registry.register(PORTAL_FILE_META);
        this.ensurePortalFileTable();
    }

    /** 返回数据库执行器，供专用业务服务复用。 */
    public DbExecutor db() {
        return db;
    }

    /** 返回模型注册表，供专用业务服务按 key 取元数据。 */
    public ModelRegistry registry() {
        return registry;
    }

    /** 按内部表 key 读取元数据，缺失时返回统一业务错误。 */
    public ModelMeta meta(String key) {
        ModelMeta meta = registry.get(key);
        if (meta == null) {
            throw ApiError.internal("业务配置不可用，请联系管理员");
        }
        return meta;
    }

    /** 按主键读取一行并还原为业务字段名，不存在时返回 null。 */
    public Map<String, Object> findOne(ModelMeta meta, String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        return db.toBusinessRow(meta, db.findById(meta, id.trim()));
    }

    /** 按主键读取一行，不存在时抛出 404。 */
    public Map<String, Object> requireOne(ModelMeta meta, String id) {
        Map<String, Object> row = findOne(meta, id);
        if (row == null) {
            throw ApiError.notFound("记录不存在或已删除");
        }
        return row;
    }

    /** 按条件查询并还原为业务字段名列表，最多保留扫描上限行数。 */
    public List<Map<String, Object>> rows(Query query) {
        query.setDialect(db.dialect());
        query.limit = query.limit == null ? MAX_SCAN : Math.min(query.limit, MAX_SCAN);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> raw : db.selectAll(query)) {
            out.add(db.toBusinessRow(query.meta, raw));
        }
        return out;
    }

    /** 按条件查询首行并还原为业务字段名。 */
    public Map<String, Object> first(Query query) {
        query.limit = 1L;
        List<Map<String, Object>> rows = rows(query);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    /** 按元数据白名单插入一行，主键缺失时自动生成文本主键。 */
    public String insert(ModelMeta meta, Map<String, Object> row) {
        Map<String, Object> data = new LinkedHashMap<>(row);
        String id = text(data, meta.idField().name);
        if (id.isEmpty()) {
            id = uuid();
            data.put(meta.idField().name, id);
        }
        db.insert(meta, data);
        return id;
    }

    /** 按元数据白名单更新一行。 */
    public void update(ModelMeta meta, String id, Map<String, Object> row) {
        db.update(meta, id, row);
    }

    /** 按元数据白名单删除一行。 */
    public void delete(ModelMeta meta, String id) {
        db.delete(meta, id);
    }

    /**
     * 校验管理端令牌并要求达到管理员等级。
     *
     * @param authorization 认证请求头原文，由控制层从请求中提取
     * @return 重建后的权限快照
     */
    public PermissionSnapshot requireAdmin(String authorization) {
        PermissionSnapshot snapshot = auth.authenticate(authorization);
        if (snapshot.level() < ModelPermission.ADMIN) {
            throw ApiError.forbidden("没有管理该业务的权限");
        }
        return snapshot;
    }

    /**
     * 按入口编号校验用户侧身份，拒绝跨端口令牌与停用账号。
     *
     * @param authorization 认证请求头原文，由控制层从请求中提取
     * @param portal 入口编号，仅支持教师端与学生端
     * @return 当前用户侧身份快照
     */
    public PortalIdentity requirePortal(String authorization, String portal) {
        if (!"teacher".equals(portal) && !"student".equals(portal)) {
            throw ApiError.badRequest("入口不存在");
        }
        String token = authorization != null && authorization.startsWith("Bearer ")
            ? authorization.substring("Bearer ".length()).trim() : "";
        if (token.isEmpty()) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        TokenService.Claims claims = tokens.verify(token);
        if (!claims.isPortal(portal)) {
            throw ApiError.unauthorized("登录状态与当前入口不匹配，请重新登录");
        }
        ModelMeta accountMeta = meta("sysPortalUser");
        Map<String, Object> row = findOne(accountMeta, claims.uid());
        if (row == null || longOf(row, "tokenVersion", 0L) != claims.ver()) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        // ---- 入口与账号状态逐请求重建 ----
        String portalId = text(row, "portalId");
        Map<String, Object> portalRow = findOne(meta("sysPortal"), portalId);
        String status = text(row, "status");
        boolean allowed = portalRow != null
            && portal.equals(text(portalRow, "code"))
            && ("teacher".equals(portal) ? "ACTIVE".equals(status)
                : "STUDYING".equals(status) || "GRADUATED".equals(status));
        if (!allowed) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        return new PortalIdentity(
            text(row, "id"), text(row, "profileId"), portal,
            text(row, "name"), text(row, "account"), status
        );
    }

    /**
     * 将已通过认证的用户侧身份快照转换为业务身份，不依赖 HTTP 类型。
     *
     * @param user 当前用户侧身份快照
     * @return 业务身份
     */
    public static PortalIdentity identity(PortalAuthService.PortalUser user) {
        if (user == null) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        return new PortalIdentity(user.id(), user.profileId(), user.portal(),
            user.name(), user.account(), user.status());
    }

    /** 写入审计记录；审计失败只降级告警，不影响业务提交。 */
    public void audit(String actorId, String action, String model, String targetId, String detail, String ip) {
        ModelMeta auditMeta = registry.get("auditLog");
        if (auditMeta == null) {
            return;
        }
        try {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("actorId", actorId == null ? "" : actorId);
            row.put("action", action);
            row.put("model", model);
            row.put("targetId", targetId == null ? "" : targetId);
            row.put("detail", detail == null ? "" : detail);
            row.put("ip", ip == null ? "-" : ip);
            row.put("createdAt", now());
            db.insert(auditMeta, row);
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(FileAccessService.class)
                .warn("审计写入失败，已降级跳过：{}", e.getMessage() == null ? "" : e.getMessage());
        }
    }

    /** 解析审计来源地址，缺失时记为短横线；请求头由控制层提取后传入。 */
    public static String clientIp(String forwardedFor) {
        if (forwardedFor == null || forwardedFor.isBlank()) {
            return "-";
        }
        String first = forwardedFor.split(",", -1)[0].trim();
        return first.isEmpty() ? "-" : first;
    }

    /** 将上传字节写入文件表，统一执行非空与 10MB 上限校验。 */
    public String storeFile(String createBy, String name, String contentType, byte[] data, boolean chatPrivate) {
        if (data == null || data.length == 0) {
            throw ApiError.badRequest("请选择要上传的文件");
        }
        if (data.length > MAX_FILE_SIZE) {
            throw ApiError.badRequest("文件超过 10MB 上限");
        }
        ModelMeta meta = meta("sysFile");
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", uuid());
        row.put("name", sanitizeName(name));
        row.put("contentType", contentType == null || contentType.isBlank()
            ? "application/octet-stream" : contentType.trim());
        row.put("size", (long) data.length);
        row.put("data", data);
        row.put("createBy", createBy == null ? "" : createBy);
        row.put("chatPrivate", chatPrivate);
        row.put("createdAt", now());
        db.insert(meta, row);
        return text(row, "id");
    }

    /** 按文件主键读取字节内容，兼容二进制列与历史文本编码。 */
    public byte[] readFileBytes(String fileId) {
        Map<String, Object> row = findOne(meta("sysFile"), fileId);
        if (row == null) {
            throw ApiError.notFound("文件不存在或已被删除");
        }
        Object raw = row.get("data");
        if (raw instanceof byte[] bytes) {
            return bytes;
        }
        if (raw instanceof String text) {
            try {
                return Base64.getDecoder().decode(text.trim());
            } catch (IllegalArgumentException e) {
                throw ApiError.notFound("文件不存在或已被删除");
            }
        }
        throw ApiError.notFound("文件不存在或已被删除");
    }

    /** 读取文件元数据，供下载响应头使用。 */
    public Map<String, Object> fileInfo(String fileId) {
        return requireOne(meta("sysFile"), fileId);
    }

    /** 校验文件头魔数与扩展名一致，避免仅改后缀名的伪装文件入库。 */
    public static boolean checkSignature(String ext, byte[] data) {
        if (data == null) {
            return false;
        }
        return switch (ext) {
            case "pdf" -> startsWith(data, "%PDF-");
            case "doc" -> startsWith(data, new byte[]{(byte) 0xD0, (byte) 0xCF, 0x11, (byte) 0xE0,
                (byte) 0xA1, (byte) 0xB1, 0x1A, (byte) 0xE1});
            case "docx", "zip" -> startsWith(data, new byte[]{'P', 'K', 0x03, 0x04});
            case "rar" -> startsWith(data, new byte[]{'R', 'a', 'r', '!', 0x1A, 0x07});
            case "7z" -> startsWith(data, new byte[]{'7', 'z', (byte) 0xBC, (byte) 0xAF, 0x27, 0x1C});
            default -> false;
        };
    }

    /** 清洗原始文件名，去掉路径与换行控制字符并限制长度。 */
    public static String sanitizeName(String original) {
        if (original == null || original.isBlank()) {
            return "未命名文件";
        }
        String base = original.replace('\\', '/');
        int slash = base.lastIndexOf('/');
        if (slash >= 0) {
            base = base.substring(slash + 1);
        }
        StringBuilder cleaned = new StringBuilder();
        for (char c : base.toCharArray()) {
            if (c != '\r' && c != '\n' && c != '\t') {
                cleaned.append(c);
            }
        }
        String trimmed = cleaned.toString().trim();
        if (trimmed.isEmpty()) {
            return "未命名文件";
        }
        if (trimmed.codePointCount(0, trimmed.length()) > 200) {
            int start = trimmed.length() - 200;
            return trimmed.substring(Math.max(0, start));
        }
        return trimmed;
    }

    /** 判断届别是否已结束归档，结束后不再允许上传该届毕业论文。 */
    public boolean cohortClosed(int cohort) {
        return !cohortClosedReason(cohort).isEmpty();
    }

    /** 返回届别归档结论说明，未归档时返回空串。 */
    public String cohortClosedReason(int cohort) {
        int currentYear = LocalDateTime.now().getYear();
        if (currentYear > cohort) {
            return cohort + "届已过";
        }
        Query query = Query.of(meta("disStudent"));
        int total = 0;
        int graduated = 0;
        int active = 0;
        for (Map<String, Object> row : rows(query)) {
            if (longOf(row, "cohort", 0L) != cohort) {
                continue;
            }
            total++;
            String status = text(row, "status");
            if ("STUDYING".equals(status) || "SUSPENDED".equals(status)) {
                active++;
            } else if ("GRADUATED".equals(status)) {
                graduated++;
            }
        }
        return total > 0 && graduated > 0 && active == 0 ? cohort + "届已全部毕业归档" : "";
    }

    /**
     * 按论文所属届别的分数比例重算总评成绩与等级。
     *
     * <p>未配置考试标注成绩时，考试权重按论文与答辩权重等比回摊；未开始的过程性评价项写 0。
     */
    public void recomputeComprehensiveScore(String thesisPaperId) {
        ModelMeta scoreMeta = meta("disScore");
        Map<String, Object> score = findOne(scoreMeta, thesisPaperId);
        if (score == null) {
            return;
        }
        Map<String, Object> paper = findOne(meta("disPaper"), thesisPaperId);
        int cohort = (int) longOf(paper, "cohort", 0L);
        BigDecimal[] weights = weightsForCohort(cohort);
        BigDecimal thesis = decimal(score, "thesisScore");
        BigDecimal defense = decimal(score, "defenseScore");
        BigDecimal exam = decimal(score, "examScore");
        BigDecimal tw = weights[0];
        BigDecimal dw = weights[1];
        BigDecimal ew = weights[2];
        BigDecimal comprehensive;
        if (exam != null && ew.compareTo(BigDecimal.ZERO) > 0) {
            comprehensive = thesis.multiply(tw).add(defense.multiply(dw)).add(exam.multiply(ew));
        } else {
            BigDecimal base = tw.add(dw);
            if (base.compareTo(BigDecimal.ZERO) > 0) {
                comprehensive = thesis.multiply(tw.divide(base, 8, RoundingMode.HALF_UP))
                    .add(defense.multiply(dw.divide(base, 8, RoundingMode.HALF_UP)));
            } else {
                comprehensive = defense;
            }
        }
        comprehensive = round(comprehensive, 1);
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("comprehensiveScore", comprehensive.toPlainString());
        patch.put("grade", gradeOf(comprehensive));
        update(scoreMeta, thesisPaperId, patch);
    }

    /** 读取指定届别生效的论文、答辩、考试三项比例。 */
    public BigDecimal[] weightsForCohort(int cohort) {
        BigDecimal tw = new BigDecimal("0.4000");
        BigDecimal dw = new BigDecimal("0.6000");
        BigDecimal ew = new BigDecimal("0.0000");
        Query query = Query.of(meta("sysSetting"));
        for (Map<String, Object> row : rows(query)) {
            String key = text(row, "settingKey");
            String value = text(row, "settingValue");
            switch (key) {
                case "dis_thesis_weight" -> tw = decimal(value, tw);
                case "dis_defense_weight" -> dw = decimal(value, dw);
                case "dis_exam_weight" -> ew = decimal(value, ew);
                default -> {
                    if (cohort > 0 && key.equals("dis_cohort_weights_" + cohort) && !value.isEmpty()) {
                        String[] parts = value.split("\\|", -1);
                        BigDecimal cw = decimal(parts.length > 0 ? parts[0] : "", tw);
                        BigDecimal cd = decimal(parts.length > 1 ? parts[1] : "", dw);
                        BigDecimal ce = decimal(parts.length > 2 ? parts[2] : "", ew);
                        tw = cw;
                        dw = cd;
                        ew = ce;
                    }
                }
            }
        }
        return new BigDecimal[]{tw, dw, ew};
    }

    /** 按总评成绩换算等级。 */
    public static String gradeOf(BigDecimal score) {
        if (score.compareTo(new BigDecimal("90")) >= 0) {
            return "优秀";
        }
        if (score.compareTo(new BigDecimal("80")) >= 0) {
            return "良好";
        }
        if (score.compareTo(new BigDecimal("70")) >= 0) {
            return "中等";
        }
        if (score.compareTo(new BigDecimal("60")) >= 0) {
            return "及格";
        }
        return "不及格";
    }

    /** 生成当前本地时间的统一文本格式。 */
    public static String now() {
        return LocalDateTime.now().format(TIME_FORMAT);
    }

    /** 生成文本主键。 */
    public static String uuid() {
        return UUID.randomUUID().toString();
    }

    /** 读取字符串或数字字段并去除首尾空白，缺失时返回空串。 */
    public static String text(Map<?, ?> row, String key) {
        return row == null ? "" : text(row.get(key));
    }

    /** 将字符串或数字转为去空白文本，其余类型返回空串。 */
    public static String text(Object value) {
        if (value instanceof String s) {
            return s.trim();
        }
        if (value instanceof Number n) {
            return n.toString();
        }
        return "";
    }

    /** 兼容布尔、字符串与数字三种布尔表达，缺失或类型不符时回退默认值。 */
    public static boolean bool(Map<?, ?> row, String key, boolean fallback) {
        return row == null ? fallback : bool(row.get(key), fallback);
    }

    /** 将常见布尔表达转换为布尔值。 */
    public static boolean bool(Object value, boolean fallback) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof String s) {
            return switch (s.trim().toLowerCase(Locale.ROOT)) {
                case "1", "true", "yes" -> true;
                case "0", "false", "no" -> false;
                default -> fallback;
            };
        }
        if (value instanceof Number n) {
            return n.longValue() != 0;
        }
        return fallback;
    }

    /** 读取整数或数字字符串，缺失或无法解析时回退默认值。 */
    public static long longOf(Map<?, ?> row, String key, long fallback) {
        return row == null ? fallback : longOf(row.get(key), fallback);
    }

    /** 解析整数或数字字符串。 */
    public static long longOf(Object value, long fallback) {
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value instanceof String s) {
            try {
                return Long.parseLong(s.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    /** 读取小数字段，缺失或格式非法时返回 null。 */
    public static BigDecimal decimal(Map<?, ?> row, String key) {
        return row == null ? null : decimal(row.get(key), null);
    }

    /** 解析小数，失败时返回兜底值。 */
    public static BigDecimal decimal(Object value, BigDecimal fallback) {
        String raw = text(value);
        if (raw.isEmpty()) {
            return fallback;
        }
        try {
            return new BigDecimal(raw);
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    /** 强制解析参数小数，缺失或非数字时转为中文业务错误。 */
    public static BigDecimal requireDecimal(Object value, String label) {
        BigDecimal parsed = decimal(value, null);
        if (parsed == null) {
            throw ApiError.badRequest(label + "必须是数字");
        }
        return parsed;
    }

    /** 四舍五入保留指定小数位，远离零舍入。 */
    public static BigDecimal round(BigDecimal value, int scale) {
        return value.setScale(scale, RoundingMode.HALF_UP);
    }

    /** 计算平均值并保留一位小数，无样本时返回 0。 */
    public static BigDecimal average(Collection<BigDecimal> values) {
        if (values == null || values.isEmpty()) {
            return BigDecimal.ZERO;
        }
        BigDecimal sum = BigDecimal.ZERO;
        for (BigDecimal value : values) {
            if (value != null) {
                sum = sum.add(value);
            }
        }
        return round(sum.divide(BigDecimal.valueOf(values.size()), 8, RoundingMode.HALF_UP), 1);
    }

    /** 解析现网统一格式时间，格式非法时返回 null。 */
    public static LocalDateTime parseDateTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return LocalDateTime.parse(raw.trim(), TIME_FORMAT);
        } catch (Exception ignored) {
            return null;
        }
    }

    /** 用户侧身份快照，仅参与业务归属判定。 */
    public record PortalIdentity(String id, String profileId, String portal,
                                 String name, String account, String status) {}

    // ---- 内部装配 ----

    /** 按现网声明构造分类文件内部表字段。 */
    private static FieldDef portalField(String name, String column, String label,
                                        FieldType ty, RustType rust, int order, boolean required) {
        return new FieldDef(name, column, label, ty, order, false, false,
            ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN, rust, null, null, null, false,
            required ? new Validator(true, label + "不能为空", 0, 0, null, null, null) : Validator.NONE);
    }

    /** 幂等补齐分类文件内部表，列名与列类型均来自元数据白名单。 */
    private void ensurePortalFileTable() {
        SqlDialect sql = db.sqlDialect();
        StringBuilder ddl = new StringBuilder("CREATE TABLE IF NOT EXISTS ")
            .append(sql.quote(PORTAL_FILE_META.table)).append(" (");
        boolean first = true;
        for (FieldDef field : PORTAL_FILE_META.columnFields()) {
            if (!first) {
                ddl.append(", ");
            }
            first = false;
            ddl.append(sql.quote(field.column)).append(' ')
                .append(sql.columnType(field.rust, field));
        }
        ddl.append(')');
        try (Connection connection = dataSource.getConnection();
             Statement statement = connection.createStatement()) {
            statement.execute(ddl.toString());
        } catch (Exception e) {
            throw ApiError.internal("业务配置不可用，请联系管理员");
        }
    }

    /** 判断字节数组是否以前缀开头。 */
    private static boolean startsWith(byte[] data, String prefix) {
        return startsWith(data, prefix.getBytes(java.nio.charset.StandardCharsets.US_ASCII));
    }

    /** 判断字节数组是否以指定魔数开头。 */
    private static boolean startsWith(byte[] data, byte[] prefix) {
        if (data.length < prefix.length) {
            return false;
        }
        for (int i = 0; i < prefix.length; i++) {
            if (data[i] != prefix[i]) {
                return false;
            }
        }
        return true;
    }
}
