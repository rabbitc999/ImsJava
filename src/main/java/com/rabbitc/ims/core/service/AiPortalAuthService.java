package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.db.query.Query;
import com.rabbitc.ims.security.TokenService;
import org.springframework.stereotype.Service;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 用户侧身份核验服务，供支付与用户侧助手共用。
 *
 * <p>每次调用都从库重建账号状态、归属与失效标记，令牌只保存主键、版本、侧别与入口编号；
 * 工具执行前调用 {@link #reload} 再次核对令牌版本，防止权限撤销后仍可操作。
 * 管理端令牌或入口编号不匹配一律按未登录处理，不与管理员身份混用。
 */
@Service
public class AiPortalAuthService {

    /** 用户侧入口编号：教师端。 */
    public static final String PORTAL_TEACHER = "teacher";
    /** 用户侧入口编号：学生端。 */
    public static final String PORTAL_STUDENT = "student";
    /** 学生可发起缴费的账号状态。 */
    public static final String STUDENT_STUDYING = "STUDYING";

    /** 用户侧账号快照，字段与 Rust 侧 PortalUser 口径一致。 */
    public record PortalIdentity(
            String id,
            String portal,
            String account,
            String name,
            String status,
            String profileId,
            String departmentId,
            long version,
            Set<String> permissions
    ) {
        /** 是否为允许登录的学生端状态。 */
        public boolean studentLoginAllowed() {
            return List.of("STUDYING", "GRADUATED").contains(status);
        }

        /** 是否为允许登录的教师端状态。 */
        public boolean teacherLoginAllowed() {
            return List.of("ACTIVE", "ON_LEAVE").contains(status);
        }
    }

    /** 数据库执行器。 */
    private final DbExecutor db;
    /** 令牌服务。 */
    private final TokenService tokens;
    /** 用户侧账号表元数据。 */
    private final ModelMeta accountMeta;
    /** 用户侧入口表元数据。 */
    private final ModelMeta portalMeta;

    /**
     * 构造用户侧身份核验服务。
     *
     * @param db 数据库执行器
     * @param tokens 令牌服务
     * @param crud 通用 CRUD 服务，用于读取内部模型元数据
     */
    public AiPortalAuthService(DbExecutor db, TokenService tokens, CrudService crud) {
        this.db = db;
        this.tokens = tokens;
        this.accountMeta = crud.registry().requireInternal("sysPortalUser");
        this.portalMeta = crud.registry().requireInternal("sysPortal");
    }

    /**
     * 校验 Authorization 头并从库重建当前用户侧身份。
     *
     * @param header Authorization 请求头
     * @param portal 期望的入口编号，teacher 或 student
     * @return 用户侧身份快照
     */
    public PortalIdentity authenticate(String header, String portal) {
        String expected = validPortal(portal);
        String token = header == null || !header.startsWith("Bearer ")
                ? "" : header.substring("Bearer ".length()).trim();
        if (token.isEmpty()) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        TokenService.Claims claims = tokens.verify(token);
        if (!TokenService.isPortal(claims, expected)) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        PortalIdentity identity = load(claims.uid(), expected);
        if (identity.version() != claims.ver()) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        return identity;
    }

    /**
     * 工具执行前从库重新加载当前用户，核对失效标记与账号状态。
     *
     * @param uid 账号主键
     * @param portal 入口编号
     * @param expectedVersion 请求令牌中的版本号
     * @return 最新身份快照
     */
    public PortalIdentity reload(String uid, String portal, long expectedVersion) {
        PortalIdentity identity = load(uid, validPortal(portal));
        if (identity.version() != expectedVersion) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        return identity;
    }

    /**
     * 按主键读取用户侧账号并校验入口启用与登录状态。
     *
     * @param uid 账号主键
     * @param portal 入口编号
     * @return 身份快照
     */
    public PortalIdentity load(String uid, String portal) {
        String expected = validPortal(portal);
        Map<String, Object> raw = db.findById(accountMeta, uid == null ? "" : uid);
        if (raw == null) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        Map<String, Object> row = db.toBusinessRow(accountMeta, raw);
        String portalId = AuthService.text(row, "portalId").orElse("");
        Map<String, Object> portalRaw = db.findById(portalMeta, portalId);
        Map<String, Object> portalRow = db.toBusinessRow(portalMeta, portalRaw);
        String code = AuthService.text(portalRow, "code").orElse("");
        if (!expected.equals(code) || !portalEnabled(portalRow)) {
            throw ApiError.unauthorized("登录状态已失效，请重新登录");
        }
        String status = AuthService.text(row, "status").orElse("");
        boolean allowed = PORTAL_STUDENT.equals(expected) ? studentAllowed(status) : teacherAllowed(status);
        if (!allowed) {
            throw ApiError.forbidden("账号当前状态不可登录");
        }
        Set<String> permissions = permissionsOf(expected);
        return new PortalIdentity(
                AuthService.text(row, "id").orElse(uid),
                expected,
                AuthService.text(row, "account").orElse(""),
                AuthService.text(row, "name").orElse(""),
                status,
                AuthService.text(row, "profileId").orElse(""),
                AuthService.text(row, "departmentId").orElse(""),
                AuthService.intVal(row, "tokenVersion").orElse(0L),
                permissions
        );
    }

    /** 按入口返回该侧可用的权限点集合，与管理端权限隔离。 */
    public Set<String> permissionsOf(String portal) {
        if (PORTAL_TEACHER.equals(portal)) {
            return Set.copyOf(new LinkedHashSet<>(List.of(
                    "portal:view", "portal:teacher", "portal:ai:use"
            )));
        }
        return Set.copyOf(new LinkedHashSet<>(List.of(
                "portal:view", "portal:student", "portal:ai:use"
        )));
    }

    /** 校验入口编号合法性。 */
    public static String validPortal(String portal) {
        if (!PORTAL_TEACHER.equals(portal) && !PORTAL_STUDENT.equals(portal)) {
            throw ApiError.notFound("入口不存在");
        }
        return portal;
    }

    /** 判断入口是否启用，缺省视为启用以兼容历史数据。 */
    private static boolean portalEnabled(Map<String, Object> row) {
        Object enabled = row == null ? null : row.get("enabled");
        return !(enabled instanceof Boolean flag) || flag;
    }

    /** 学生端可登录状态：在读与已毕业可只读查看归档与成绩。 */
    private static boolean studentAllowed(String status) {
        return "STUDYING".equals(status) || "GRADUATED".equals(status);
    }

    /** 教师端可登录状态：在职与休假可登录。 */
    private static boolean teacherAllowed(String status) {
        return status == null || status.isEmpty() || "ACTIVE".equals(status) || "ON_LEAVE".equals(status);
    }

    /** 查询指定用户侧入口元数据，供业务模块复用。 */
    public ModelMeta portalMeta() {
        return portalMeta;
    }

    /** 查询指定用户侧账号元数据，供业务模块复用。 */
    public ModelMeta accountMeta() {
        return accountMeta;
    }

    /** 按条件查询入口表，供业务模块读取入口名称等信息。 */
    public List<Map<String, Object>> findPortals(Query query) {
        return db.selectAll(query);
    }
}
