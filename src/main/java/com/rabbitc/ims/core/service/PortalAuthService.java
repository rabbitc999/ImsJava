package com.rabbitc.ims.core.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.OperatorType;
import com.rabbitc.ims.common.util.Redact;
import com.rabbitc.ims.core.model.PageResult;
import com.rabbitc.ims.db.query.ModelRegistry;
import com.rabbitc.ims.db.query.Query;
import com.rabbitc.ims.security.PasswordHash;
import com.rabbitc.ims.security.PermissionSnapshot;
import com.rabbitc.ims.security.PortalTokenService;
import com.rabbitc.ims.security.TokenService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;

/**
 * 用户侧账号与认证服务，移植自 Rust 侧 {@code ims_core::portal_auth}。
 *
 * <p>账号存于 {@code sysPortalUser}，令牌带侧别与入口编号；每次请求从库重建身份与权限快照，
 * 并核对令牌版本与账号状态。验证码与一次性确认凭证只保留摘要，有效期 5 分钟、最多尝试 5 次，
 * 确认凭证 10 分钟且仅可消费一次。所有表名与列名均来自 {@link ModelRegistry}，业务值一律参数绑定。
 */
@Service
public class PortalAuthService {

    /** 验证码有效期（秒）。 */
    private static final long CODE_TTL_SECONDS = 300;
    /** 验证码最多尝试次数。 */
    private static final int CODE_MAX_ATTEMPTS = 5;
    /** 一次性确认凭证与首次设密凭证有效期（秒）。 */
    private static final long ONCE_TTL_SECONDS = 600;
    /** 同一用途与邮箱的发码冷却时间（秒）。 */
    private static final long SEND_COOLDOWN_SECONDS = 60;
    /** 管理端列表每页上限。 */
    private static final long MAX_PAGE_SIZE = 100;
    /** 密码长度下限。 */
    private static final int MIN_PASSWORD_LENGTH = 8;
    /** 密码长度上限。 */
    private static final int MAX_PASSWORD_LENGTH = 64;
    /** 关键字搜索命中上界。 */
    private static final long KEYWORD_LIMIT = 2000;

    /** 学生端入口编号。 */
    public static final String PORTAL_STUDENT = PortalTokenService.PORTAL_STUDENT;
    /** 教师端入口编号。 */
    public static final String PORTAL_TEACHER = PortalTokenService.PORTAL_TEACHER;

    /** 学生端允许登录的账号状态。 */
    private static final String STUDENT_LOGIN_STATUS = "STUDYING";
    /** 教师端允许登录的账号状态。 */
    private static final String TEACHER_LOGIN_STATUS = "ACTIVE";
    /** 学生端状态允许值。 */
    private static final Set<String> STUDENT_STATUSES = Set.of("STUDYING", "GRADUATED", "SUSPENDED", "WITHDRAWN");
    /** 教师端状态允许值。 */
    private static final Set<String> TEACHER_STATUSES = Set.of("ACTIVE", "ON_LEAVE", "RETIRED", "DISABLED");

    /** 无入口表记录时学生端使用的稳定主键。 */
    private static final String FALLBACK_STUDENT_PORTAL_ID = "00000000-0000-4000-8000-000000000001";
    /** 无入口表记录时教师端使用的稳定主键。 */
    private static final String FALLBACK_TEACHER_PORTAL_ID = "00000000-0000-4000-8000-000000000002";

    /** 管理端用户列表允许输出的字段白名单，密码摘要永不入选。 */
    private static final List<String> ADMIN_USER_FIELDS = List.of(
        "id", "portalId", "account", "name", "gender", "cohort", "status",
        "email", "emailVerified", "profileId", "departmentId", "createdAt"
    );
    /** 发信配置字段白名单。 */
    private static final List<String> EMAIL_SETTING_KEYS = List.of(
        "host", "port", "username", "password", "fromName", "fromAddress", "simulated"
    );
    /** 发信配置敏感字段。 */
    private static final Set<String> EMAIL_SECRET_KEYS = Set.of("password");
    /** 短信配置字段白名单。 */
    private static final List<String> SMS_SETTING_KEYS = List.of(
        "provider", "signName", "templateCode", "accessKeyId", "accessKeySecret", "enabled", "simulated"
    );
    /** 短信配置敏感字段。 */
    private static final Set<String> SMS_SECRET_KEYS = Set.of("accessKeySecret");
    /** 凭据脱敏掩码。 */
    private static final String MASKED_SECRET = "******";
    /** 设置值分片长度，避免超出列宽。 */
    private static final int KV_CHUNK_SIZE = 200;

    /** 紧凑 JSON 序列化器，供一次性凭证与配置读写复用。 */
    private static final ObjectMapper MAPPER = new ObjectMapper()
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);
    /** 密码学随机数发生器。 */
    private static final SecureRandom RANDOM = new SecureRandom();
    /** 时间格式化器，与现网日期时间字符串口径一致。 */
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");

    /** 数据库执行器。 */
    private final DbExecutor db;
    /** 模型注册表。 */
    private final ModelRegistry registry;
    /** 侧别令牌服务。 */
    private final PortalTokenService portalTokens;
    /** 进程内随机秘值，与验证码一起参与摘要，避免库内摘要被离线比对。 */
    private final String pepper;
    /** 模拟验证码。 */
    private final String mockCode;
    /** 是否启用本地模拟验证码。 */
    private final boolean mockEnabled;

    /** 用户侧登录结果：成功登录或需要首次设置密码。 */
    public sealed interface LoginOutcome permits Ready, NeedPasswordSetup {}

    /** 登录成功，返回用户侧令牌与身份快照。 */
    public record Ready(String token, PortalUser user) implements LoginOutcome {}

    /** 账号尚未设置密码，只返回一次性设密凭证，不签发业务令牌。 */
    public record NeedPasswordSetup(String setupToken, String message) implements LoginOutcome {}

    /** 邮箱验证与确认凭证的用途。 */
    public enum VerifyPurpose {
        /** 注册新账号。 */
        REGISTER("REGISTER"),
        /** 已登录修改密码。 */
        CHANGE_PASSWORD("CHANGE_PASSWORD"),
        /** 找回或重置密码。 */
        RESET_PASSWORD("RESET_PASSWORD"),
        /** 换绑邮箱：验证原邮箱。 */
        CHANGE_EMAIL_UNBIND("CHANGE_EMAIL_UNBIND"),
        /** 换绑邮箱：验证新邮箱。 */
        CHANGE_EMAIL_BIND("CHANGE_EMAIL_BIND"),
        /** 首次设置登录密码。 */
        FIRST_PASSWORD("FIRST_PASSWORD");

        /** 落库与校验使用的用途常量。 */
        private final String value;

        VerifyPurpose(String value) {
            this.value = value;
        }

        /** 返回用途常量名。 */
        public String value() {
            return value;
        }

        /** 解析接口传入的用途，兼容中文业务名称。 */
        public static VerifyPurpose parse(String raw) {
            String key = raw == null ? "" : raw.trim().toUpperCase(Locale.ROOT);
            return switch (key) {
                case "REGISTER", "注册" -> REGISTER;
                case "CHANGE_PASSWORD", "修改密码", "改密" -> CHANGE_PASSWORD;
                case "RESET_PASSWORD", "重置密码", "找回密码" -> RESET_PASSWORD;
                case "CHANGE_EMAIL_UNBIND", "解绑邮箱", "原邮箱" -> CHANGE_EMAIL_UNBIND;
                case "CHANGE_EMAIL_BIND", "绑定邮箱", "新邮箱" -> CHANGE_EMAIL_BIND;
                case "FIRST_PASSWORD", "首次设密", "首次设置密码" -> FIRST_PASSWORD;
                default -> throw ApiError.badRequest("验证用途不正确");
            };
        }
    }

    /** 用户侧登录身份：每次请求从库重建，令牌只提供主键、侧别与失效版本。 */
    public record PortalUser(
        String id,
        String account,
        String name,
        String gender,
        Integer cohort,
        String status,
        String portal,
        Set<String> permissions,
        long tokenVersion,
        String profileId,
        String departmentId
    ) {
        /** 规范化集合与空串，防止快照在请求期间被篡改。 */
        public PortalUser {
            id = id == null ? "" : id;
            account = account == null ? "" : account;
            name = name == null ? "" : name;
            gender = gender == null ? "" : gender;
            status = status == null ? "" : status;
            portal = portal == null ? "" : portal;
            profileId = profileId == null ? "" : profileId;
            departmentId = departmentId == null ? "" : departmentId;
            permissions = permissions == null ? Set.of() : Set.copyOf(permissions);
        }

        /** 是否拥有指定入口权限点。 */
        public boolean hasPermission(String code) {
            return code != null && !code.isEmpty() && permissions.contains(code);
        }

        /** 生成 /auth/me 与登录响应的身份快照，不含版本与归属内部字段。 */
        public Map<String, Object> view() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("id", id);
            out.put("account", account);
            out.put("name", name);
            out.put("gender", gender);
            if (cohort != null) {
                out.put("cohort", cohort);
            }
            out.put("status", status);
            out.put("portal", portal);
            out.put("permissions", new TreeSet<>(permissions));
            return out;
        }
    }

    /** 邮箱验证码与一次性确认凭证的内部记录，只以摘要形式落库。 */
    private record CodeRecord(String purpose, String email, String portal, String uid,
                              String digest, int attempts, long sentAt, long expiresAt, boolean simulated) {}

    /** 一次性凭证载荷，明文只返回调用方一次，库内只保留其摘要键。 */
    private record OnceRecord(String kind, String purpose, String email, String portal,
                              String uid, long expiresAt, String nonce) {}

    /** 由 Spring 装配构造服务，模拟模式从环境变量读取，缺省与运行配置一致。 */
    @Autowired
    public PortalAuthService(DbExecutor db, ModelRegistry registry, TokenService tokens) {
        this(db, registry, tokens, mockEnabledFromEnv(), mockCodeFromEnv());
    }

    /**
     * 以显式模拟配置构造服务，便于隔离测试。
     *
     * @param db 数据库执行器
     * @param registry 模型注册表
     * @param tokens 令牌签名服务
     * @param mockEnabled 是否启用模拟验证码
     * @param mockCode 模拟验证码
     */
    public PortalAuthService(DbExecutor db, ModelRegistry registry, TokenService tokens,
                             boolean mockEnabled, String mockCode) {
        this.db = db;
        this.registry = registry;
        this.portalTokens = new PortalTokenService(tokens);
        this.pepper = randomHex(32);
        this.mockEnabled = mockEnabled;
        this.mockCode = mockCode == null || mockCode.trim().isEmpty() ? "123456" : mockCode.trim();
    }

    // ---- 登录与身份 ----

    /**
     * 按入口编号与账号密码登录；状态不符或账号不存在统一返回同一失败提示。
     *
     * <p>密码摘要为空时返回一次性设密凭证，不签发业务令牌，业务接口仍不可访问。
     */
    @Transactional
    public LoginOutcome login(String portal, String account, String password) {
        String entry = validPortal(portal);
        String trimmed = account == null ? "" : account.trim();
        if (trimmed.isEmpty()) {
            throw ApiError.badRequest("请输入账号");
        }
        Map<String, Object> row = findByAccount(entry, trimmed).orElse(null);
        if (row == null || !loginStatusAllowed(entry, text(row, "status").orElse(""))) {
            audit(null, "账号登录", "用户侧账号", null, portalLabel(entry) + "登录失败", "-");
            throw ApiError.unauthorized("账号或密码不正确");
        }
        String uid = text(row, "id").orElse("");
        String stored = text(row, "passwordHash").orElse("");
        if (stored.isEmpty()) {
            String setupToken = issueOnce(new OnceRecord(
                "setup", VerifyPurpose.FIRST_PASSWORD.value(), text(row, "email").orElse(""),
                entry, uid, nowTs() + ONCE_TTL_SECONDS, randomHex(16)
            ));
            audit(null, "首次设置密码", "用户侧账号", uid, portalLabel(entry) + "账号需要设置密码", "-");
            return new NeedPasswordSetup(setupToken, "该账号尚未设置密码，请先设置登录密码");
        }
        if (!PasswordHash.verify(password, stored)) {
            audit(null, "账号登录", "用户侧账号", uid, portalLabel(entry) + "登录失败", "-");
            throw ApiError.unauthorized("账号或密码不正确");
        }
        if (PasswordHash.needsUpgrade(stored)) {
            Map<String, Object> upgrade = new LinkedHashMap<>();
            upgrade.put("passwordHash", PasswordHash.hash(password));
            db.update(accountMeta(), uid, upgrade);
        }
        PortalUser user = snapshot(row, entry, permissionsOf(entry));
        String token = portalTokens.issuePortal(user.id(), user.tokenVersion(), entry);
        audit(null, "账号登录", "用户侧账号", user.id(), portalLabel(entry) + "登录成功", "-");
        return new Ready(token, user);
    }

    /** 校验请求头中的用户侧令牌，并从库重建权限快照与账号状态。 */
    public PortalUser authenticate(String header, String portal) {
        String entry = validPortal(portal);
        String token = PortalTokenService.bearer(header);
        if (token == null) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        TokenService.Claims claims = portalTokens.verifyPortal(token, entry);
        Map<String, Object> row = db.toBusinessRow(accountMeta(), db.findById(accountMeta(), claims.uid()));
        if (row.isEmpty() || claims.ver() != AuthService.intVal(row, "tokenVersion").orElse(0L)) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        checkPortalAndStatus(row, entry);
        return snapshot(row, entry, permissionsOf(entry));
    }

    /** 按主键从库重新加载用户侧身份与权限，供工具执行前核对失效标记。 */
    public PortalUser loadPortalUser(String uid, String portal) {
        String entry = validPortal(portal);
        Map<String, Object> row = db.toBusinessRow(accountMeta(), db.findById(accountMeta(), uid));
        if (row.isEmpty()) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        checkPortalAndStatus(row, entry);
        return snapshot(row, entry, permissionsOf(entry));
    }

    /** 退出登录：递增失效标记，使该账号此前签发的全部令牌立即失效。 */
    @Transactional
    public void logout(String header, String portal, String ip) {
        PortalUser user = authenticate(header, portal);
        bumpVersion(user.id(), ip);
    }

    // ---- 邮箱验证码与确认凭证 ----

    /** 发送邮箱验证码；验证码只存摘要，模拟模式在响应中直接给出验证码并标注模拟。 */
    @Transactional
    public Map<String, Object> sendEmailCode(String portal, VerifyPurpose purpose,
                                             String email, String uid, String ip) {
        String entry = validPortal(portal);
        String normalized = normalizeEmail(email);
        String targetUid = uid == null || uid.isBlank()
            ? findByEmail(normalized).map(row -> text(row, "id").orElse("")).orElse("")
            : uid.trim();
        String key = codeKey(purpose, normalized, entry);
        Optional<String> existing = kvGet(key);
        if (existing.isPresent()) {
            CodeRecord record = readCode(existing.get());
            if (record.sentAt() + SEND_COOLDOWN_SECONDS > nowTs()) {
                throw ApiError.badRequest("发送过于频繁，请稍后重试");
            }
        }
        String code = generateCode();
        CodeRecord record = new CodeRecord(
            purpose.value(), normalized, entry, targetUid,
            codeDigest(pepper, purpose, normalized, entry, targetUid, code),
            0, nowTs(), nowTs() + CODE_TTL_SECONDS, mockEnabled
        );
        kvSet(key, writeJson(record));
        audit(null, "发送邮箱验证码", "用户侧账号", targetUid,
            portalLabel(entry) + " " + purpose.value() + " 发送验证码" + (mockEnabled ? "（模拟）" : ""), ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("simulated", mockEnabled);
        if (mockEnabled) {
            out.put("message", "模拟模式：验证码为 " + code + "，仅用于本地联调");
            out.put("mockCode", code);
        } else {
            out.put("message", "验证码已发送，请查收邮件");
        }
        return out;
    }

    /** 校验邮箱验证码（5 分钟有效、最多尝试 5 次、常量时间比对摘要），通过后签发一次性确认凭证。 */
    @Transactional
    public String verifyEmailCode(String portal, VerifyPurpose purpose, String email,
                                  String code, String uid, String ip) {
        String entry = validPortal(portal);
        String normalized = normalizeEmail(email);
        String targetUid = uid == null ? "" : uid.trim();
        String key = codeKey(purpose, normalized, entry);
        Optional<String> raw = kvGet(key);
        if (raw.isEmpty()) {
            throw ApiError.badRequest("验证码不正确或已失效");
        }
        CodeRecord record = readCode(raw.get());
        long ts = nowTs();
        if (record.expiresAt() < ts || record.attempts() >= CODE_MAX_ATTEMPTS
            || !record.purpose().equals(purpose.value()) || !record.email().equals(normalized)
            || !record.portal().equals(entry)
            || (!record.uid().isEmpty() && !targetUid.isEmpty() && !record.uid().equals(targetUid))) {
            kvDelete(key);
            audit(null, "校验邮箱验证码", "用户侧账号", targetUid,
                portalLabel(entry) + " " + purpose.value() + " 验证码失效", ip);
            throw ApiError.badRequest("验证码不正确或已失效");
        }
        String expected = codeDigest(pepper, purpose, normalized, entry, targetUid, code == null ? "" : code.trim());
        if (!constantTimeEquals(record.digest(), expected)) {
            int attempts = record.attempts() + 1;
            if (attempts >= CODE_MAX_ATTEMPTS) {
                kvDelete(key);
            } else {
                kvSet(key, writeJson(new CodeRecord(record.purpose(), record.email(), record.portal(),
                    record.uid(), record.digest(), attempts, record.sentAt(), record.expiresAt(), record.simulated())));
            }
            audit(null, "校验邮箱验证码", "用户侧账号", targetUid,
                portalLabel(entry) + " " + purpose.value() + " 验证码错误", ip);
            throw ApiError.badRequest("验证码不正确或已失效");
        }
        String confirm = issueOnce(new OnceRecord(
            "confirm", purpose.value(), normalized, entry, targetUid, ts + ONCE_TTL_SECONDS, randomHex(16)
        ));
        kvDelete(key);
        audit(null, "校验邮箱验证码", "用户侧账号", targetUid,
            portalLabel(entry) + " " + purpose.value() + " 邮箱验证通过", ip);
        return confirm;
    }

    /** 为已登录账号把邮箱验证码换成指定用途的一次性确认凭证，绑定邮箱只从库读取。 */
    public String confirmForCurrentUser(String portal, String uid, VerifyPurpose purpose, String code, String ip) {
        String entry = validPortal(portal);
        Map<String, Object> row = db.toBusinessRow(accountMeta(), db.findById(accountMeta(), uid));
        if (row.isEmpty()) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        return verifyEmailCode(entry, purpose, text(row, "email").orElse(""), code, uid, ip);
    }

    /**
     * 首次设置登录密码：核对一次性设密凭证后写入密码摘要并递增失效标记。
     *
     * <p>不填写邮箱时直接设密并保留原绑定邮箱；填写邮箱时按确认凭证或验证码完成邮箱验证。
     */
    @Transactional
    public LoginOutcome setupPassword(String portal, String setupToken, String email, String code,
                                      String confirmToken, String newPassword, String ip) {
        String entry = validPortal(portal);
        String emailInput = email == null ? "" : email.trim();
        String normalized = emailInput.isEmpty() ? "" : normalizeEmail(emailInput);
        requireStrong(newPassword);
        OnceRecord setup = consumeOnce(setupToken, "setup");
        if (!setup.portal().equals(entry) || !setup.purpose().equals(VerifyPurpose.FIRST_PASSWORD.value())) {
            throw ApiError.unauthorized("设密凭证已失效，请重新登录");
        }
        Map<String, Object> row = db.toBusinessRow(accountMeta(), db.findById(accountMeta(), setup.uid()));
        if (row.isEmpty()) {
            throw ApiError.unauthorized("设密凭证已失效，请重新登录");
        }
        checkPortalAndStatus(row, entry);
        // ---- 邮箱核对：不填写邮箱时直接设密；填写时真实发信须与原绑定一致，模拟联调可改绑 ----
        String boundEmail = text(row, "email").orElse("");
        boolean sameEmail = boundEmail.equalsIgnoreCase(normalized);
        if (!normalized.isEmpty()) {
            if (!sameEmail && !mockEnabled) {
                throw ApiError.badRequest("邮箱与该账号绑定的邮箱不一致");
            }
            if (confirmToken != null && !confirmToken.isBlank()) {
                OnceRecord confirm = consumeOnce(confirmToken, "confirm");
                requireConfirm(confirm, VerifyPurpose.FIRST_PASSWORD, entry, normalized, setup.uid());
            } else {
                String token = verifyEmailCode(entry, VerifyPurpose.FIRST_PASSWORD, normalized, code, setup.uid(), ip);
                consumeOnce(token, "confirm");
            }
        }
        long version = AuthService.intVal(row, "tokenVersion").orElse(0L) + 1;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("passwordHash", PasswordHash.hash(newPassword));
        body.put("tokenVersion", version);
        if (!normalized.isEmpty()) {
            body.put("emailVerified", true);
            if (!sameEmail) {
                body.put("email", normalized);
            }
        }
        db.update(accountMeta(), setup.uid(), body);
        audit(null, "首次设置密码", "用户侧账号", setup.uid(), portalLabel(entry) + "账号完成设密", ip);
        PortalUser user = snapshot(row, entry, permissionsOf(entry));
        return new Ready(portalTokens.issuePortal(user.id(), version, entry), user);
    }

    /** 学生端注册：校验邮箱确认凭证后建立账号，不信任客户端传入的归属字段。 */
    @Transactional
    public LoginOutcome register(String portal, String account, String password, String name,
                                 String gender, Integer cohort, String email, String confirmToken, String ip) {
        // ---- 入口、字段与密码强度校验及一次性凭证核对 ----
        String entry = validPortal(portal);
        if (!PORTAL_STUDENT.equals(entry)) {
            throw ApiError.forbidden("仅学生端支持自助注册");
        }
        String normalized = normalizeEmail(email);
        String trimmedAccount = account == null ? "" : account.trim();
        String trimmedName = name == null ? "" : name.trim();
        if (trimmedAccount.length() < 3 || trimmedAccount.length() > 64
            || !trimmedAccount.matches("[A-Za-z0-9_.-]{3,64}")) {
            throw ApiError.badRequest("登录账号需为 3–64 位字母、数字或下划线");
        }
        if (trimmedName.isEmpty() || trimmedName.codePointCount(0, trimmedName.length()) > 32) {
            throw ApiError.badRequest("姓名不能为空且最长 32 个字符");
        }
        requireStrong(password);
        OnceRecord confirm = consumeOnce(confirmToken, "confirm");
        requireConfirm(confirm, VerifyPurpose.REGISTER, entry, normalized, "");
        // ---- 账号与邮箱唯一性检查 ----
        String portalId = portalId(entry);
        Query dup = queryOf(accountMeta());
        dup.whereEq("portalId", portalId);
        dup.whereEq("account", trimmedAccount);
        if (db.count(dup) > 0) {
            throw ApiError.conflict("该登录账号已存在，请直接登录");
        }
        if (emailInUse(normalized)) {
            throw ApiError.conflict("该邮箱已绑定其他账号");
        }
        // ---- 事务内建号、审计与签发令牌 ----
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("portalId", portalId);
        row.put("account", trimmedAccount);
        row.put("passwordHash", PasswordHash.hash(password));
        row.put("name", trimmedName);
        row.put("gender", gender == null ? "" : gender.trim());
        if (cohort != null) {
            row.put("cohort", cohort);
        }
        row.put("status", STUDENT_LOGIN_STATUS);
        row.put("email", normalized);
        row.put("emailVerified", true);
        row.put("profileId", "");
        row.put("departmentId", "");
        row.put("tokenVersion", 0L);
        row.put("createdAt", nowStamp());
        row.put("id", Redact.uuidV4());
        db.insert(accountMeta(), row);
        String uid = text(row, "id").orElse("");
        audit(null, "用户侧注册", "用户侧账号", uid, "学生端注册成功", ip);
        PortalUser user = snapshot(row, entry, permissionsOf(entry));
        return new Ready(portalTokens.issuePortal(uid, 0L, entry), user);
    }

    /** 已登录修改密码：校验原密码与邮箱确认凭证，成功后作废旧令牌。 */
    @Transactional
    public LoginOutcome changePassword(String portal, PortalUser user, String currentPassword,
                                       String newPassword, String confirmToken, String ip) {
        String entry = validPortal(portal);
        requireStrong(newPassword);
        Map<String, Object> row = db.toBusinessRow(accountMeta(), db.findById(accountMeta(), user.id()));
        if (row.isEmpty()) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        checkPortalAndStatus(row, entry);
        if (!PasswordHash.verify(currentPassword, text(row, "passwordHash").orElse(""))) {
            audit(null, "修改密码", "用户侧账号", user.id(), "原密码不正确", ip);
            throw ApiError.badRequest("原密码不正确");
        }
        String email = text(row, "email").orElse("");
        OnceRecord confirm = consumeOnce(confirmToken, "confirm");
        requireConfirm(confirm, VerifyPurpose.CHANGE_PASSWORD, entry, email, user.id());
        long version = AuthService.intVal(row, "tokenVersion").orElse(0L) + 1;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("passwordHash", PasswordHash.hash(newPassword));
        body.put("tokenVersion", version);
        db.update(accountMeta(), user.id(), body);
        audit(null, "修改密码", "用户侧账号", user.id(), "修改密码成功", ip);
        PortalUser snapshot = snapshot(row, entry, permissionsOf(entry));
        return new Ready(portalTokens.issuePortal(snapshot.id(), version, entry), snapshot);
    }

    /** 未登录找回密码：校验邮箱确认凭证后设置新密码并作废旧令牌。 */
    @Transactional
    public LoginOutcome resetPassword(String portal, String email, String newPassword,
                                      String confirmToken, String ip) {
        String entry = validPortal(portal);
        String normalized = normalizeEmail(email);
        requireStrong(newPassword);
        OnceRecord confirm = consumeOnce(confirmToken, "confirm");
        requireConfirm(confirm, VerifyPurpose.RESET_PASSWORD, entry, normalized, "");
        Map<String, Object> row = findByEmail(normalized)
            .orElseThrow(() -> ApiError.badRequest("验证已失效，请重新验证邮箱"));
        checkPortalAndStatus(row, entry);
        String uid = text(row, "id").orElse("");
        long version = AuthService.intVal(row, "tokenVersion").orElse(0L) + 1;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("passwordHash", PasswordHash.hash(newPassword));
        body.put("tokenVersion", version);
        db.update(accountMeta(), uid, body);
        audit(null, "重置密码", "用户侧账号", uid, "找回密码成功", ip);
        PortalUser snapshot = snapshot(row, entry, permissionsOf(entry));
        return new Ready(portalTokens.issuePortal(uid, version, entry), snapshot);
    }

    /** 换绑邮箱：同时校验原邮箱解绑凭证与新邮箱绑定凭证，成功后作废旧令牌。 */
    @Transactional
    public LoginOutcome changeEmail(String portal, PortalUser user, String confirmUnbind,
                                    String confirmBind, String ip) {
        String entry = validPortal(portal);
        Map<String, Object> row = db.toBusinessRow(accountMeta(), db.findById(accountMeta(), user.id()));
        if (row.isEmpty()) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        checkPortalAndStatus(row, entry);
        String oldEmail = text(row, "email").orElse("");
        OnceRecord unbind = consumeOnce(confirmUnbind, "confirm");
        OnceRecord bind = consumeOnce(confirmBind, "confirm");
        requireConfirm(unbind, VerifyPurpose.CHANGE_EMAIL_UNBIND, entry, oldEmail, user.id());
        requireConfirm(bind, VerifyPurpose.CHANGE_EMAIL_BIND, entry, bind.email(), user.id());
        if (bind.email().equals(oldEmail) || emailInUse(bind.email())) {
            throw ApiError.conflict("新邮箱已被使用，请更换后重试");
        }
        long version = AuthService.intVal(row, "tokenVersion").orElse(0L) + 1;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("email", bind.email());
        body.put("emailVerified", true);
        body.put("tokenVersion", version);
        db.update(accountMeta(), user.id(), body);
        audit(null, "更换绑定邮箱", "用户侧账号", user.id(), "邮箱换绑成功", ip);
        row.put("email", bind.email());
        PortalUser snapshot = snapshot(row, entry, permissionsOf(entry));
        return new Ready(portalTokens.issuePortal(snapshot.id(), version, entry), snapshot);
    }

    /** 短信验证接口预留：不发送也不校验短信，只返回业务化提示。 */
    public void smsUnavailable(String ip) {
        audit(null, "短信验证请求", "用户侧账号", null, "短信验证暂未开通", ip);
        throw new ApiError(501, "暂未开通短信验证，请使用邮箱验证");
    }

    // ---- 管理端只读与密码处置 ----

    /** 管理端分页查询用户侧账号，输出字段走白名单，密码摘要永不读取。 */
    public Map<String, Object> adminListUsers(String portal, String keyword, String sort,
                                              String order, long page, long size) {
        // ---- 入口与关键字条件组装（参数绑定与两段式命中） ----
        ModelMeta meta = accountMeta();
        Query query = queryOf(meta);
        if (portal != null && !portal.isBlank()) {
            query.whereEq("portalId", portalId(validPortal(portal)));
        }
        if (keyword != null && !keyword.isBlank()) {
            String kw = keyword.trim();
            if (kw.codePointCount(0, kw.length()) > 64) {
                throw ApiError.badRequest("搜索内容过长");
            }
            LinkedHashSet<String> hits = new LinkedHashSet<>();
            for (String field : List.of("account", "name", "email")) {
                Query probe = queryOf(meta);
                probe.whereValue(field, OperatorType.LIKE, kw);
                probe.limit = KEYWORD_LIMIT;
                for (Map<String, Object> raw : db.selectAll(probe)) {
                    Map<String, Object> row = db.toBusinessRow(meta, raw);
                    text(row, "id").ifPresent(hits::add);
                    if (hits.size() >= KEYWORD_LIMIT) {
                        break;
                    }
                }
                if (hits.size() >= KEYWORD_LIMIT) {
                    break;
                }
            }
            if (hits.isEmpty()) {
                Map<String, Object> empty = new LinkedHashMap<>();
                empty.put("rows", List.of());
                empty.put("total", 0L);
                empty.put("page", Math.max(1, page));
                empty.put("size", Math.min(MAX_PAGE_SIZE, Math.max(1, size)));
                empty.put("pages", 0L);
                return empty;
            }
            query.inValues("id", hits);
        }
        // ---- 总数统计与排序白名单 ----
        long safePage = Math.max(1, page);
        long safeSize = Math.min(MAX_PAGE_SIZE, Math.max(1, size));
        String sortField = switch (sort == null ? "" : sort) {
            case "account", "name", "status", "cohort" -> sort;
            default -> "createdAt";
        };
        boolean desc = !"asc".equalsIgnoreCase(order == null ? "" : order);
        query.orderBy(sortField, desc);
        PageResult result = db.page(query, safePage, safeSize);
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> raw : result.rows()) {
            Map<String, Object> business = db.toBusinessRow(meta, raw);
            Map<String, Object> out = new LinkedHashMap<>();
            for (String field : ADMIN_USER_FIELDS) {
                if (business.containsKey(field)) {
                    out.put(field, business.get(field));
                }
            }
            out.put("statusText", statusLabel(text(business, "portalId").orElse(""),
                text(business, "status").orElse("")));
            rows.add(out);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rows", rows);
        out.put("total", result.total());
        out.put("page", result.page());
        out.put("size", result.size());
        out.put("pages", result.pages());
        return out;
    }

    /** 管理端查看用户侧账号详情，输出字段走白名单。 */
    public Map<String, Object> adminGetUser(String id) {
        Map<String, Object> row = db.toBusinessRow(accountMeta(), db.findById(accountMeta(), id));
        if (row.isEmpty()) {
            throw ApiError.notFound("账号不存在");
        }
        Map<String, Object> out = new LinkedHashMap<>();
        for (String field : ADMIN_USER_FIELDS) {
            if (row.containsKey(field)) {
                out.put(field, row.get(field));
            }
        }
        out.put("statusText", statusLabel(text(row, "portalId").orElse(""), text(row, "status").orElse("")));
        return out;
    }

    /** 管理端调整账号状态，同时递增失效标记使旧令牌立即失效。 */
    @Transactional
    public Map<String, Object> adminUpdateStatus(PermissionSnapshot admin, String id, String status, String ip) {
        Map<String, Object> row = db.toBusinessRow(accountMeta(), db.findById(accountMeta(), id));
        if (row.isEmpty()) {
            throw ApiError.notFound("账号不存在");
        }
        String portal = portalOfId(text(row, "portalId").orElse(""));
        Set<String> allowed = PORTAL_STUDENT.equals(portal) ? STUDENT_STATUSES : TEACHER_STATUSES;
        String value = status == null ? "" : status.trim();
        if (!allowed.contains(value)) {
            throw ApiError.badRequest("账号状态不在允许范围内");
        }
        long version = AuthService.intVal(row, "tokenVersion").orElse(0L) + 1;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("status", value);
        body.put("tokenVersion", version);
        db.update(accountMeta(), id, body);
        audit(admin.uid(), "调整账号状态", "用户侧账号", id,
            portalLabel(portal) + "账号状态调整为 " + value, ip);
        return adminGetUser(id);
    }

    /** 管理端清空账号密码并作废旧令牌，绝不查看、返回或代为设置密码。 */
    @Transactional
    public Map<String, Object> adminClearPassword(PermissionSnapshot admin, String id, String ip) {
        Map<String, Object> row = db.toBusinessRow(accountMeta(), db.findById(accountMeta(), id));
        if (row.isEmpty()) {
            throw ApiError.notFound("账号不存在");
        }
        String portal = portalOfId(text(row, "portalId").orElse(""));
        long version = AuthService.intVal(row, "tokenVersion").orElse(0L) + 1;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("passwordHash", "");
        body.put("tokenVersion", version);
        db.update(accountMeta(), id, body);
        audit(admin.uid(), "清空登录密码", "用户侧账号", id,
            portalLabel(portal) + "账号密码已清空，需经邮箱验证重设", ip);
        return adminGetUser(id);
    }

    /** 管理端读取用户侧入口列表。 */
    public List<Map<String, Object>> adminListPortals() {
        Query query = queryOf(portalMeta());
        query.orderBy("sortNo", false);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> raw : db.selectAll(query)) {
            out.add(portalView(db.toBusinessRow(portalMeta(), raw)));
        }
        return out;
    }

    /** 管理端新增或修改用户侧入口；id 为空表示新增。 */
    @Transactional
    public Map<String, Object> adminSavePortal(PermissionSnapshot admin, String id,
                                               Map<String, Object> body, String ip) {
        // ---- 入口字段校验与待写列收敛 ----
        ModelMeta meta = portalMeta();
        Map<String, Object> row = new LinkedHashMap<>();
        String code = text(body, "code").map(String::trim).filter(s -> !s.isEmpty()).orElse(null);
        if (code != null) {
            if (code.length() > 32 || !code.matches("[A-Za-z0-9_-]+")) {
                throw ApiError.badRequest("入口编号需为 3–32 位字母、数字、下划线或连字符");
            }
            row.put("code", code);
        }
        String name = text(body, "name").map(String::trim).filter(s -> !s.isEmpty()).orElse(null);
        if (name != null) {
            if (name.codePointCount(0, name.length()) > 64) {
                throw ApiError.badRequest("入口名称最长 64 个字符");
            }
            row.put("name", name);
        }
        if (body != null && body.get("description") != null) {
            row.put("description", String.valueOf(body.get("description")).trim());
        }
        if (body != null && body.get("enabled") instanceof Boolean flag) {
            row.put("enabled", flag);
        }
        if (body != null && body.get("sortNo") instanceof Number number) {
            row.put("sortNo", (int) Math.min(Integer.MAX_VALUE, number.longValue()));
        }
        // ---- 按编号分支执行更新或新增 ----
        String target;
        if (id != null && !id.isBlank()) {
            if (db.findById(meta, id) == null) {
                throw ApiError.notFound("入口不存在");
            }
            db.update(meta, id, row);
            target = id;
        } else {
            if (!row.containsKey("code") || !row.containsKey("name")) {
                throw ApiError.badRequest("入口编号与名称不能为空");
            }
            row.putIfAbsent("enabled", true);
            row.put("id", Redact.uuidV4());
            db.insert(meta, row);
            target = text(row, "id").orElse("");
        }
        audit(admin.uid(), "维护用户侧入口", "用户侧入口", target, "保存入口配置成功", ip);
        return adminGetPortal(target);
    }

    /** 管理端读取邮箱发信参数，连接凭据统一脱敏展示。 */
    public Map<String, Object> adminEmailSettings() {
        return readChannelSettings("portal:email-settings", EMAIL_SETTING_KEYS, EMAIL_SECRET_KEYS);
    }

    /** 管理端保存邮箱发信参数，传入脱敏掩码时保留原凭据。 */
    @Transactional
    public Map<String, Object> adminSaveEmailSettings(PermissionSnapshot admin,
                                                      Map<String, Object> body, String ip) {
        return saveChannelSettings(admin, "portal:email-settings", EMAIL_SETTING_KEYS,
            EMAIL_SECRET_KEYS, body, ip);
    }

    /** 管理端读取短信参数（接口预留），凭据统一脱敏展示。 */
    public Map<String, Object> adminSmsSettings() {
        return readChannelSettings("portal:sms-settings", SMS_SETTING_KEYS, SMS_SECRET_KEYS);
    }

    /** 管理端保存短信参数（接口预留）。 */
    @Transactional
    public Map<String, Object> adminSaveSmsSettings(PermissionSnapshot admin,
                                                   Map<String, Object> body, String ip) {
        return saveChannelSettings(admin, "portal:sms-settings", SMS_SETTING_KEYS,
            SMS_SECRET_KEYS, body, ip);
    }

    // ---- 内部流程 ----

    /** 取用户侧账号表元数据，未注册时返回服务不可用。 */
    private ModelMeta accountMeta() {
        return requireMeta("sysPortalUser", "账号服务暂不可用");
    }

    /** 取用户侧入口表元数据。 */
    private ModelMeta portalMeta() {
        return requireMeta("sysPortal", "入口服务暂不可用");
    }

    /** 取系统设置表元数据。 */
    private ModelMeta settingMeta() {
        return requireMeta("sysSetting", "配置服务暂不可用");
    }

    /** 按模型 key 读取元数据并统一转换异常文案。 */
    private ModelMeta requireMeta(String key, String message) {
        ModelMeta meta = registry.get(key);
        if (meta == null) {
            throw ApiError.internal(message);
        }
        return meta;
    }

    /** 构造当前方言的元数据白名单查询。 */
    private Query queryOf(ModelMeta meta) {
        return Query.withDialect(meta, db.dialect());
    }

    /** 按入口编码解析入口主键；入口被停用则拒绝，无记录时回落稳定主键。 */
    private String portalId(String portal) {
        Query query = queryOf(portalMeta());
        query.whereEq("code", portal);
        query.limit = 1L;
        List<Map<String, Object>> rows = db.selectAll(query);
        if (rows.isEmpty()) {
            return fallbackPortalId(portal);
        }
        Map<String, Object> row = db.toBusinessRow(portalMeta(), rows.getFirst());
        if (Boolean.FALSE.equals(row.get("enabled"))) {
            throw ApiError.forbidden("该入口暂未开放");
        }
        return text(row, "id").orElseGet(() -> fallbackPortalId(portal));
    }

    /** 按入口主键反查编码，无记录时按稳定主键回落，未知主键返回空串。 */
    private String portalOfId(String portalId) {
        if (portalId.isEmpty()) {
            return "";
        }
        Query query = queryOf(portalMeta());
        query.whereEq("id", portalId);
        query.limit = 1L;
        List<Map<String, Object>> rows = db.selectAll(query);
        if (!rows.isEmpty()) {
            return text(db.toBusinessRow(portalMeta(), rows.getFirst()), "code").orElse("");
        }
        return switch (portalId) {
            case FALLBACK_STUDENT_PORTAL_ID -> PORTAL_STUDENT;
            case FALLBACK_TEACHER_PORTAL_ID -> PORTAL_TEACHER;
            default -> "";
        };
    }

    /** 按入口与账号查找账号；命中多条视为数据异常，避免歧义登录。 */
    private Optional<Map<String, Object>> findByAccount(String portal, String account) {
        Query query = queryOf(accountMeta());
        query.whereEq("portalId", portalId(portal));
        query.whereEq("account", account);
        query.limit = 2L;
        List<Map<String, Object>> rows = db.selectAll(query);
        if (rows.size() > 1) {
            throw ApiError.internal("账号数据异常，请联系管理员");
        }
        return rows.isEmpty() ? Optional.empty()
            : Optional.of(db.toBusinessRow(accountMeta(), rows.getFirst()));
    }

    /** 按邮箱查找账号；命中多条视为数据异常，避免找回密码发给错误账号。 */
    private Optional<Map<String, Object>> findByEmail(String email) {
        Query query = queryOf(accountMeta());
        query.whereEq("email", email);
        query.limit = 2L;
        List<Map<String, Object>> rows = db.selectAll(query);
        if (rows.size() > 1) {
            throw ApiError.internal("账号数据异常，请联系管理员");
        }
        return rows.isEmpty() ? Optional.empty()
            : Optional.of(db.toBusinessRow(accountMeta(), rows.getFirst()));
    }

    /** 判断邮箱是否已被任意账号占用。 */
    private boolean emailInUse(String email) {
        Query query = queryOf(accountMeta());
        query.whereEq("email", email);
        return db.count(query) > 0;
    }

    /** 核对账号所属入口与登录状态，不符时统一按登录失效处理。 */
    private void checkPortalAndStatus(Map<String, Object> row, String portal) {
        String rowPortal = portalOfId(text(row, "portalId").orElse(""));
        if (!rowPortal.equals(portal) || !loginStatusAllowed(portal, text(row, "status").orElse(""))) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
    }

    /** 从数据库行与权限集合重建用户侧身份快照，不信任令牌中的权限与姓名。 */
    private PortalUser snapshot(Map<String, Object> row, String portal, Set<String> permissions) {
        Integer cohort = AuthService.intVal(row, "cohort").map(Long::intValue).orElse(null);
        return new PortalUser(
            text(row, "id").orElse(""),
            text(row, "account").orElse(""),
            text(row, "name").orElse(""),
            text(row, "gender").orElse(""),
            cohort,
            text(row, "status").orElse(""),
            portal,
            permissions,
            AuthService.intVal(row, "tokenVersion").orElse(0L),
            text(row, "profileId").orElse(""),
            text(row, "departmentId").orElse("")
        );
    }

    /** 读取入口权限配置，未配置或为空时回退到该入口的默认权限集合。 */
    private Set<String> permissionsOf(String portal) {
        String raw = kvGet("portal:permissions:" + portal).orElse("");
        Set<String> configured = new LinkedHashSet<>();
        if (!raw.isBlank()) {
            try {
                List<String> parsed = MAPPER.readValue(raw, new com.fasterxml.jackson.core.type.TypeReference<List<String>>() {});
                if (parsed != null) {
                    configured.addAll(parsed);
                }
            } catch (Exception ignored) {
                // 权限配置损坏时回退默认权限集合，避免用户完全无法登录。
            }
        }
        return configured.isEmpty() ? defaultPermissions(portal) : Set.copyOf(configured);
    }

    /** 递增令牌版本并使该账号此前签发的令牌全部失效。 */
    private void bumpVersion(String uid, String ip) {
        Map<String, Object> row = db.toBusinessRow(accountMeta(), db.findById(accountMeta(), uid));
        if (row.isEmpty()) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tokenVersion", AuthService.intVal(row, "tokenVersion").orElse(0L) + 1);
        db.update(accountMeta(), uid, body);
        audit(null, "更新登录状态", "用户侧账号", uid, "登录状态已更新", ip);
    }

    /** 由用途、邮箱与入口生成验证码键摘要，隔离不同用途的验证码。 */
    private String codeKey(VerifyPurpose purpose, String email, String portal) {
        return sha256Hex("portal|code|" + purpose.value() + "|" + email + "|" + portal);
    }

    /** 生成六位数字验证码；真实模式拒绝使用与模拟码相同的固定值。 */
    private String generateCode() {
        if (mockEnabled) {
            return mockCode;
        }
        for (int i = 0; i < 8; i++) {
            String code = String.format(Locale.ROOT, "%06d", RANDOM.nextInt(1_000_000));
            if (!code.equals(mockCode)) {
                return code;
            }
        }
        throw ApiError.internal("验证码生成失败，请稍后重试");
    }

    /** 在独立短事务中签发一次性凭证，供登录设密流程使用。 */
    private String issueOnce(OnceRecord record) {
        String token = randomHex(32);
        String key = "portal|once|" + token;
        kvSet(key, writeJson(record));
        return token;
    }

    /** 按摘要键取出并立即删除一次性凭证，校验凭证类型与 10 分钟有效期。 */
    private OnceRecord consumeOnce(String token, String kind) {
        String trimmed = token == null ? "" : token.trim();
        if (trimmed.length() < 32) {
            throw ApiError.badRequest("验证已失效，请重新验证");
        }
        String key = "portal|once|" + trimmed;
        Optional<String> raw = kvGet(key);
        kvDelete(key);
        if (raw.isEmpty()) {
            throw ApiError.badRequest("验证已失效，请重新验证");
        }
        OnceRecord record;
        try {
            record = MAPPER.readValue(raw.get(), OnceRecord.class);
        } catch (Exception e) {
            throw ApiError.badRequest("验证已失效，请重新验证");
        }
        if (record == null || !kind.equals(record.kind()) || record.expiresAt() < nowTs()) {
            throw ApiError.badRequest("验证已失效，请重新验证");
        }
        return record;
    }

    /** 核对一次性确认凭证的用途、入口、邮箱与账号必须与当前操作完全一致。 */
    private void requireConfirm(OnceRecord record, VerifyPurpose purpose,
                                String portal, String email, String uid) {
        if (!record.purpose().equals(purpose.value()) || !record.portal().equals(portal)
            || !record.email().equals(email) || !record.uid().equals(uid)) {
            throw ApiError.badRequest("验证已失效，请重新验证邮箱");
        }
    }

    // ---- 通用键值存储（表名与列名全部来自元数据，长值按分片写入） ----

    /** 设置键最长 64 字符；超长键先取摘要作为分片前缀。 */
    private static String kvPrefix(String key) {
        if (key.length() + 6 <= 64) {
            return key;
        }
        return "kv:" + sha256Hex(key).substring(0, 32);
    }

    /** 生成分片设置键，序号补零保证按字典序读取时顺序正确。 */
    private static String kvChunkKey(String key, int index) {
        return kvPrefix(key) + String.format(Locale.ROOT, "#%04d", index);
    }

    /** 构造匹配该键所有分片的查询前缀。 */
    private static String kvLike(String key) {
        return kvPrefix(key) + "#";
    }

    /** 按序读取该键的所有分片值；无分片时返回空。 */
    private Optional<String> kvGet(String key) {
        ModelMeta meta = settingMeta();
        Query query = queryOf(meta);
        query.whereValue("settingKey", OperatorType.STARTS_WITH, kvLike(key));
        query.orderBy("settingKey", false);
        List<Map<String, Object>> chunks = new ArrayList<>();
        for (Map<String, Object> raw : db.selectAll(query)) {
            Map<String, Object> row = db.toBusinessRow(meta, raw);
            chunks.add(row);
        }
        if (chunks.isEmpty()) {
            return Optional.empty();
        }
        chunks.sort(Comparator.comparing(r -> text(r, "settingKey").orElse("")));
        StringBuilder out = new StringBuilder();
        for (Map<String, Object> chunk : chunks) {
            out.append(text(chunk, "settingValue").orElse(""));
        }
        return Optional.of(out.toString());
    }

    /** 先删除旧分片再按字符安全分片写入，保证覆盖写不残留旧数据。 */
    private void kvSet(String key, String value) {
        kvDelete(key);
        ModelMeta meta = settingMeta();
        String stamp = nowStamp();
        int index = 0;
        int offset = 0;
        while (offset < value.length()) {
            int end = Math.min(value.length(), offset + KV_CHUNK_SIZE);
            String chunk = value.substring(offset, end);
            while (end < value.length() && (chunk.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > KV_CHUNK_SIZE)) {
                end--;
                chunk = value.substring(offset, end);
            }
            if (chunk.isEmpty()) {
                chunk = value.substring(offset, Math.min(value.length(), offset + 1));
                end = offset + chunk.length();
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("settingKey", kvChunkKey(key, index));
            row.put("settingValue", chunk);
            row.put("updatedAt", stamp);
            db.insert(meta, row);
            index++;
            offset = end;
        }
    }

    /** 删除该键的全部分片，并返回拼接后的原值。 */
    private Optional<String> kvDelete(String key) {
        Optional<String> value = kvGet(key);
        ModelMeta meta = settingMeta();
        Query query = queryOf(meta);
        query.whereValue("settingKey", OperatorType.STARTS_WITH, kvLike(key));
        for (Map<String, Object> raw : db.selectAll(query)) {
            Map<String, Object> row = db.toBusinessRow(meta, raw);
            String id = text(row, "id").orElse("");
            if (!id.isEmpty()) {
                db.delete(meta, id);
            }
        }
        return value;
    }

    /** 按白名单读取发信配置，密钥类字段用固定掩码替代，未配置字段返回空串。 */
    private Map<String, Object> readChannelSettings(String key, List<String> allowed, Set<String> secrets) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String field : allowed) {
            out.put(field, "");
        }
        kvGet(key).ifPresent(raw -> {
            Map<String, Object> stored = readMap(raw);
            for (String field : allowed) {
                Object value = stored.get(field);
                if (value != null) {
                    String text = String.valueOf(value);
                    out.put(field, secrets.contains(field) && !text.isEmpty() ? MASKED_SECRET : text);
                }
            }
        });
        return out;
    }

    /** 按白名单合并并保存发信配置；传入脱敏掩码时保留原密钥。 */
    private Map<String, Object> saveChannelSettings(PermissionSnapshot admin, String key,
                                                    List<String> allowed, Set<String> secrets,
                                                    Map<String, Object> body, String ip) {
        Map<String, Object> merged = kvGet(key).map(PortalAuthService::readMap).orElseGet(LinkedHashMap::new);
        if (body != null) {
            for (String field : allowed) {
                Object raw = body.get(field);
                String value = switch (raw) {
                    case String s -> s.trim();
                    case Boolean b -> b.toString();
                    case Number n -> n.toString();
                    default -> null;
                };
                if (value == null) {
                    continue;
                }
                if (value.length() > 255) {
                    throw ApiError.badRequest("配置内容过长");
                }
                if (secrets.contains(field) && MASKED_SECRET.equals(value)) {
                    continue;
                }
                merged.put(field, value);
            }
        }
        kvSet(key, writeJson(merged));
        audit(admin.uid(), "维护发信设置", "用户侧配置", null, "保存发信参数成功", ip);
        return readChannelSettings(key, allowed, secrets);
    }

    /** 记录操作审计；审计表缺失时降级跳过，不回滚业务。 */
    private void audit(String actorId, String action, String model, String targetId, String detail, String ip) {
        ModelMeta meta = registry.get("auditLog");
        if (meta == null) {
            return;
        }
        try {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("actorId", actorId == null ? "-" : actorId);
            row.put("action", action);
            row.put("model", model);
            row.put("targetId", targetId == null ? "-" : targetId);
            row.put("detail", detail);
            row.put("ip", ip == null ? "-" : ip);
            row.put("createdAt", nowStamp());
            db.insert(meta, row);
        } catch (RuntimeException ignored) {
            // 审计写入失败不影响用户侧主流程。
        }
    }

    // ---- 辅助函数 ----

    /** 账号状态是否允许登录：学生仅在读或已毕业，教师仅在职。 */
    private static boolean loginStatusAllowed(String portal, String status) {
        return switch (portal) {
            case PORTAL_STUDENT -> STUDENT_LOGIN_STATUS.equals(status) || "GRADUATED".equals(status);
            case PORTAL_TEACHER -> TEACHER_LOGIN_STATUS.equals(status);
            default -> false;
        };
    }

    /** 校验入口编号，只允许系统已定义的两个用户侧入口。 */
    private static String validPortal(String portal) {
        return PortalTokenService.validPortal(portal);
    }

    /** 面向审计与提示的入口中文名，未知入口按学生端展示。 */
    private static String portalLabel(String portal) {
        return PORTAL_TEACHER.equals(portal) ? "教师端" : "学生端";
    }

    /** 无入口表记录时按入口返回稳定主键。 */
    private static String fallbackPortalId(String portal) {
        return PORTAL_TEACHER.equals(portal) ? FALLBACK_TEACHER_PORTAL_ID : FALLBACK_STUDENT_PORTAL_ID;
    }

    /** 未配置权限时的默认权限集合。 */
    private static Set<String> defaultPermissions(String portal) {
        String[] codes = PORTAL_TEACHER.equals(portal)
            ? new String[]{"teacher:profile:view", "teacher:profile:edit", "teacher:progress:review",
                "teacher:topic:manage", "teacher:score:input", "teacher:notice:view", "teacher:ai:chat"}
            : new String[]{"student:profile:view", "student:profile:edit", "student:progress:submit",
                "student:notice:view", "student:score:view", "student:ai:chat"};
        return Set.of(codes);
    }

    /** 规范化邮箱（去首尾空白并转小写），限制 128 字符并要求包含 @。 */
    private static String normalizeEmail(String raw) {
        String email = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
        if (email.length() > 128 || !email.contains("@") || email.startsWith("@") || email.endsWith("@")) {
            throw ApiError.badRequest("邮箱格式不正确");
        }
        return email;
    }

    /** 校验密码强度：8–64 位且同时包含字母与数字。 */
    private static void requireStrong(String password) {
        String value = password == null ? "" : password;
        boolean letter = false;
        boolean digit = false;
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            letter |= (ch >= 'a' && ch <= 'z') || (ch >= 'A' && ch <= 'Z');
            digit |= ch >= '0' && ch <= '9';
        }
        if (value.length() < MIN_PASSWORD_LENGTH || value.length() > MAX_PASSWORD_LENGTH || !letter || !digit) {
            throw ApiError.badRequest("密码需为 8–64 位并包含字母和数字");
        }
    }

    /** 生成指定字节数的密码学随机数并转为十六进制字符串。 */
    private static String randomHex(int bytes) {
        byte[] buf = new byte[bytes];
        RANDOM.nextBytes(buf);
        return HexFormat.of().formatHex(buf);
    }

    /** 计算验证码摘要，绑定进程内 pepper、用途、邮箱、入口与账号，防止跨用途复用。 */
    private static String codeDigest(String pepper, VerifyPurpose purpose, String email,
                                     String portal, String uid, String code) {
        return sha256Hex(pepper + "|" + purpose.value() + "|" + email + "|" + portal + "|" + uid + "|" + code.trim());
    }

    /** 计算输入文本的 SHA-256 十六进制摘要。 */
    private static String sha256Hex(String input) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                .digest(input.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest);
        } catch (Exception e) {
            throw ApiError.internal("服务暂时不可用");
        }
    }

    /** 常量时间字符串比较，避免通过响应耗时推测验证码内容。 */
    private static boolean constantTimeEquals(String left, String right) {
        return MessageDigest.isEqual(
            left.getBytes(java.nio.charset.StandardCharsets.UTF_8),
            right.getBytes(java.nio.charset.StandardCharsets.UTF_8)
        );
    }

    /** 读取字符串或数字行字段并保留原值。 */
    private static Optional<String> text(Map<String, ?> row, String key) {
        return AuthService.text(row, key);
    }

    /** 从行数据读取字符串或数字文本。 */
    private static String str(Map<String, ?> row, String key) {
        return text(row, key).orElse("");
    }

    /** 将对象紧凑序列化为 JSON，失败时转为业务错误。 */
    private static String writeJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (JsonProcessingException e) {
            throw ApiError.internal("服务暂时不可用");
        }
    }

    /** 解析 JSON 对象，格式损坏时返回空表。 */
    private static Map<String, Object> readMap(String raw) {
        try {
            Map<String, Object> parsed = MAPPER.readValue(raw, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() {});
            return parsed == null ? new LinkedHashMap<>() : parsed;
        } catch (Exception e) {
            return new LinkedHashMap<>();
        }
    }

    /** 解析验证码记录，格式损坏时返回空记录使校验失败。 */
    private static CodeRecord readCode(String raw) {
        try {
            CodeRecord record = MAPPER.readValue(raw, CodeRecord.class);
            return record == null ? new CodeRecord("", "", "", "", "", 0, 0, 0, false) : record;
        } catch (Exception e) {
            return new CodeRecord("", "", "", "", "", 0, 0, 0, false);
        }
    }

    /** 按入口读取默认展示的入口配置字段。 */
    private Map<String, Object> adminGetPortal(String id) {
        Map<String, Object> row = db.toBusinessRow(portalMeta(), db.findById(portalMeta(), id));
        if (row.isEmpty()) {
            throw ApiError.notFound("入口不存在");
        }
        return portalView(row);
    }

    /** 只输出允许展示的入口字段。 */
    private static Map<String, Object> portalView(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : List.of("id", "code", "name", "description", "enabled", "sortNo")) {
            out.put(key, row.get(key));
        }
        return out;
    }

    /** 按入口与状态码返回中文状态文案，未知状态返回空串。 */
    private static String statusLabel(String portalId, String status) {
        if (FALLBACK_TEACHER_PORTAL_ID.equals(portalId)) {
            return switch (status) {
                case "ACTIVE" -> "在职";
                case "ON_LEAVE" -> "休假";
                case "RETIRED" -> "退休";
                case "DISABLED" -> "停用";
                default -> "";
            };
        }
        return switch (status) {
            case "STUDYING" -> "在读";
            case "GRADUATED" -> "已毕业";
            case "SUSPENDED" -> "休学";
            case "WITHDRAWN" -> "退学";
            default -> "";
        };
    }

    /** 返回当前 UTC 秒级时间戳。 */
    private static long nowTs() {
        return Instant.now().getEpochSecond();
    }

    /** 返回当前日期时间字符串。 */
    private static String nowStamp() {
        return LocalDateTime.ofInstant(Instant.now(), ZoneOffset.UTC).format(STAMP);
    }

    /** 从环境变量读取模拟验证码开关，缺省开启以匹配本地联调配置。 */
    private static boolean mockEnabledFromEnv() {
        String value = System.getenv("IMS_MOCK_VERIFY");
        if (value == null || value.isBlank()) {
            return true;
        }
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "0", "false", "no", "off" -> false;
            default -> true;
        };
    }

    /** 从环境变量读取模拟验证码，缺省为固定本地联调验证码。 */
    private static String mockCodeFromEnv() {
        String value = System.getenv("IMS_MOCK_CODE");
        return value == null || value.isBlank() ? "123456" : value.trim();
    }
}
