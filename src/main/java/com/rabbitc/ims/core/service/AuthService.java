package com.rabbitc.ims.core.service;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.ModelPermission;
import com.rabbitc.ims.db.query.Query;
import com.rabbitc.ims.security.DataScope;
import com.rabbitc.ims.security.PasswordHash;
import com.rabbitc.ims.security.PermissionSnapshot;
import com.rabbitc.ims.security.TokenService;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 管理端认证与实时权限快照服务，移植自 Rust 侧 {@code ims_security::auth::AuthService}。
 *
 * <p>令牌只保存主键、版本与过期时间，角色等级、权限点与数据范围每次请求从库重建，
 * 因此权限变更即时生效；改密或退出登录只需递增令牌版本即可作废旧令牌。
 * 认证所需五张表的元数据由启动装配注入，服务本身不硬编码表名与列名。
 */
@Service
public class AuthService {

    /** 前端 /api/auth/me 与登录响应中的用户快照形状，与现网逐字段一致。 */
    @JsonInclude(JsonInclude.Include.NON_NULL)
    public record LoginUserView(
            String id,
            String username,
            String name,
            String avatar,
            int level,
            Set<String> permissions,
            DataScope dataScope,
            String deptId,
            boolean isAdmin
    ) {}

    /** 登录结果：令牌与当前权限快照。 */
    public record AuthResult(String token, LoginUserView user, PermissionSnapshot snapshot) {}

    /** 认证所需五张元数据表，由启动装配注入。 */
    private final Map<String, ModelMeta> metas;
    /** 数据库执行器。 */
    private final DbExecutor db;
    /** 令牌服务。 */
    private final TokenService tokens;

    /**
     * 构造认证服务。
     *
     * @param db 数据库执行器
     * @param tokens 令牌服务
     * @param registry 模型注册表，通过它按 key 取五张认证表元数据
     */
    public AuthService(DbExecutor db, TokenService tokens, com.rabbitc.ims.db.query.ModelRegistry registry) {
        this.db = db;
        this.tokens = tokens;
        this.metas = Map.of(
            "user", registry.requireInternal("user"),
            "role", registry.requireInternal("role"),
            "permission", registry.requireInternal("permission"),
            "userRole", registry.requireInternal("userRole"),
            "rolePermission", registry.requireInternal("rolePermission")
        );
    }

    /** 返回令牌服务引用，供用户侧与配置服务复用。 */
    public TokenService tokens() {
        return tokens;
    }

    /**
     * 从 Authorization 头解析当前管理端身份，并校验令牌版本与账号状态。
     *
     * @param header Authorization 请求头，形如 Bearer &lt;token&gt;
     * @return 重建的权限快照
     */
    public PermissionSnapshot authenticate(String header) {
        String token = header == null || !header.startsWith("Bearer ")
                ? "" : header.substring("Bearer ".length()).trim();
        if (token.isEmpty()) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        TokenService.Claims claims = tokens.verify(token);
        if (!claims.isAdmin()) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        PermissionSnapshot snapshot = load(claims.uid());
        if (snapshot == null || claims.ver() != snapshot.version()) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        return snapshot;
    }

    /**
     * 账号密码登录；成功后按需要静默升级旧密码哈希并签发令牌。
     *
     * @param username 登录账号
     * @param password 明文密码
     * @return 令牌与用户快照
     */
    @Transactional
    public AuthResult login(String username, String password) {
        if (username == null || username.trim().isEmpty() || password == null || password.isEmpty()) {
            throw ApiError.badRequest("请输入账号和密码");
        }
        Query query = Query.of(metas.get("user"));
        query.whereEq("username", username.trim());
        List<Map<String, Object>> found = db.selectAll(query);
        if (found.isEmpty()) {
            throw ApiError.unauthorized("账号或密码不正确");
        }
        Map<String, Object> row = db.toBusinessRow(metas.get("user"), found.getFirst());
        if ("DISABLED".equals(text(row, "status"))) {
            throw ApiError.forbidden("账号已停用，请联系管理员");
        }
        String stored = text(row, "passwordHash").orElse("");
        if (!PasswordHash.verify(password, stored)) {
            throw ApiError.unauthorized("账号或密码不正确");
        }
        String uid = text(row, "id").orElse("");
        if (uid.isEmpty()) {
            throw ApiError.unauthorized("账号或密码不正确");
        }
        // ---- 静默升级旧哈希 ----
        if (PasswordHash.needsUpgrade(stored)) {
            Map<String, Object> upgrade = new LinkedHashMap<>();
            upgrade.put("passwordHash", PasswordHash.hash(password));
            db.update(metas.get("user"), uid, upgrade);
        }
        PermissionSnapshot snapshot = load(uid);
        String token = tokens.issue(snapshot.uid(), snapshot.version());
        return new AuthResult(token, viewOf(uid, row), snapshot);
    }

    /**
     * 按主键从库重建权限快照；账号停用或不存在时拒绝。
     *
     * @param uid 用户主键
     * @return 权限快照
     */
    public PermissionSnapshot load(String uid) {
        Map<String, Object> row = userRow(uid);
        if (row == null) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        if ("DISABLED".equals(text(row, "status"))) {
            throw ApiError.forbidden("账号已停用，请联系管理员");
        }
        return snapshot(row);
    }

    /**
     * 由用户行装配权限快照：等级取角色最大值，数据范围取最宽档。
     *
     * @param row 用户表数据行
     * @return 权限快照
     */
    public PermissionSnapshot snapshot(Map<String, Object> row) {
        // ---- 读取用户角色关联 ----
        String id = text(row, "id").orElse("");
        Query roleQuery = Query.of(metas.get("userRole"));
        roleQuery.whereEq("userId", id);
        List<Map<String, Object>> links = rowsOf("userRole", db.selectAll(roleQuery));
        List<String> roleIds = links.stream().map(r -> text(r, "roleId")).filter(java.util.Optional::isPresent)
                .map(java.util.Optional::get).toList();

        // ---- 汇总等级与数据范围 ----
        int level = Integer.MIN_VALUE;
        DataScope scope = DataScope.SELF;
        Set<String> permissions = new LinkedHashSet<>();
        if (!roleIds.isEmpty()) {
            Query rq = Query.of(metas.get("role"));
            rq.inValues("id", roleIds);
            for (Map<String, Object> role : rowsOf("role", db.selectAll(rq))) {
                java.util.Optional<Long> roleLevel = intVal(role, "level");
                if (roleLevel.isPresent()) {
                    level = Math.max(level, roleLevel.get().intValue());
                }
                scope = scope.wider(DataScope.parse(text(role, "dataScope").orElse(null)));
            }
            // ---- 汇总权限点 ----
            Query rp = Query.of(metas.get("rolePermission"));
            rp.inValues("roleId", roleIds);
            List<String> permissionIds = rowsOf("rolePermission", db.selectAll(rp)).stream()
                    .map(r -> text(r, "permissionId")).filter(java.util.Optional::isPresent)
                    .map(java.util.Optional::get).toList();
            if (!permissionIds.isEmpty()) {
                Query pq = Query.of(metas.get("permission"));
                pq.inValues("id", permissionIds);
                for (Map<String, Object> perm : rowsOf("permission", db.selectAll(pq))) {
                    text(perm, "code").ifPresent(permissions::add);
                }
            }
        }
        // ---- 组装权限快照 ----
        if (level == Integer.MIN_VALUE) {
            level = 0;
        }
        long version = intVal(row, "tokenVersion").orElse(0L);
        return new PermissionSnapshot(id, level, version, "admin", null,
                Set.copyOf(roleIds), Set.copyOf(permissions), scope, text(row, "deptId").orElse(null));
    }

    /**
     * 修改自己的密码，令牌版本加一并返回新令牌。
     *
     * @param current 当前权限快照
     * @param oldPassword 原密码
     * @param newPassword 新密码，至少 6 位
     * @return 重新签发的新令牌
     */
    @Transactional
    public String changePassword(PermissionSnapshot current, String oldPassword, String newPassword) {
        Map<String, Object> row = userRow(current.uid());
        if (row == null) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        if (!PasswordHash.verify(oldPassword == null ? "" : oldPassword, text(row, "passwordHash").orElse(""))) {
            throw ApiError.badRequest("原密码不正确");
        }
        requireStrong(newPassword);
        long version = intVal(row, "tokenVersion").orElse(0L) + 1;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("passwordHash", PasswordHash.hash(newPassword));
        body.put("tokenVersion", version);
        db.update(metas.get("user"), current.uid(), body);
        return tokens.issue(current.uid(), version);
    }

    /**
     * 退出登录：令牌版本加一，该用户全部已签发令牌失效。
     *
     * @param current 当前权限快照
     */
    @Transactional
    public void logout(PermissionSnapshot current) {
        Map<String, Object> row = userRow(current.uid());
        if (row == null) {
            return;
        }
        long version = intVal(row, "tokenVersion").orElse(0L) + 1;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("tokenVersion", version);
        db.update(metas.get("user"), current.uid(), body);
    }

    /**
     * 管理员重置他人密码，同时使目标用户的旧令牌失效。
     *
     * @param uid 目标用户主键
     * @param newPassword 新密码，至少 6 位
     */
    @Transactional
    public void resetPassword(String uid, String newPassword) {
        requireStrong(newPassword);
        Map<String, Object> row = userRow(uid);
        if (row == null) {
            throw ApiError.notFound("用户不存在");
        }
        long version = intVal(row, "tokenVersion").orElse(0L) + 1;
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("passwordHash", PasswordHash.hash(newPassword));
        body.put("tokenVersion", version);
        db.update(metas.get("user"), uid, body);
    }

    /** 按主键组装前端用户视图；/api/auth/me 与登录响应共用。 */
    public LoginUserView viewOf(String uid) {
        return viewOf(uid, userRow(uid));
    }

    /** 由用户行与权限快照组装前端用户视图，字段与现网逐项一致。 */
    private LoginUserView viewOf(String uid, Map<String, Object> row) {
        PermissionSnapshot snapshot = load(uid);
        String avatar = text(row, "avatar").filter(s -> !s.isEmpty()).orElse(null);
        return new LoginUserView(
            snapshot.uid(), text(row, "username").orElse(""), text(row, "name").orElse(""),
            avatar, snapshot.level(), snapshot.permissions(), snapshot.dataScope(),
            snapshot.deptId(), snapshot.level() >= ModelPermission.ADMIN
        );
    }

    // ---- 辅助 ----

    /** 按主键读取用户行并还原为业务字段名，供认证权限判定统一使用。 */
    private Map<String, Object> userRow(String uid) {
        return db.toBusinessRow(metas.get("user"), db.findById(metas.get("user"), uid));
    }

    /** 将查询行列表按指定模型元数据还原为业务字段名列表。 */
    private List<Map<String, Object>> rowsOf(String key, List<Map<String, Object>> raw) {
        ModelMeta meta = metas.get(key);
        return raw.stream().map(row -> db.toBusinessRow(meta, row)).toList();
    }

    /** 校验新密码的最低长度，强度策略由业务层按需扩展。 */
    private static void requireStrong(String password) {
        if (password == null || password.length() < 6) {
            throw ApiError.badRequest("新密码至少 6 位");
        }
    }

    /** 从行数据读取字符串或数字文本。 */
    public static java.util.Optional<String> text(Map<String, ?> row, String key) {
        if (row == null) {
            return java.util.Optional.empty();
        }
        Object value = row.get(key);
        if (value instanceof String s) {
            return java.util.Optional.of(s);
        }
        if (value instanceof Number n) {
            return java.util.Optional.of(String.valueOf(n));
        }
        return java.util.Optional.empty();
    }

    /** 从行数据读取整数值，兼容字符串数字。 */
    public static java.util.Optional<Long> intVal(Map<String, ?> row, String key) {
        Object value = row == null ? null : row.get(key);
        if (value instanceof Number n) {
            return java.util.Optional.of(n.longValue());
        }
        if (value instanceof String s) {
            try {
                return java.util.Optional.of(Long.parseLong(s.trim()));
            } catch (NumberFormatException ignored) {
                return java.util.Optional.empty();
            }
        }
        return java.util.Optional.empty();
    }
}
