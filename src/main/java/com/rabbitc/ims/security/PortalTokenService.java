package com.rabbitc.ims.security;

import com.rabbitc.ims.common.ApiError;

import java.util.Locale;

/**
 * 用户侧令牌侧别与入口校验服务，复用 {@link TokenService} 的 HMAC-SHA256 签名与载荷格式。
 *
 * <p>管理端令牌载荷仅含 {@code uid / ver / exp}，缺省侧别按管理端处理；
 * 用户侧令牌附加 {@code side = portal} 与 {@code portal = teacher|student}。
 * 因此跨端口携带另一侧令牌时签名虽合法，却会在侧别判定阶段被拒绝，返回统一 401。
 */
public final class PortalTokenService {

    /** 管理端侧别常量。 */
    public static final String SIDE_ADMIN = "admin";
    /** 用户侧侧别常量。 */
    public static final String SIDE_PORTAL = "portal";
    /** 教师端入口编号。 */
    public static final String PORTAL_TEACHER = "teacher";
    /** 学生端入口编号。 */
    public static final String PORTAL_STUDENT = "student";
    /** 统一的登录失效提示。 */
    private static final String UNAUTHORIZED = "登录状态已失效，请重新登录";

    /** 底层令牌签名服务，由管理端签名密钥构建。 */
    private final TokenService delegate;

    /**
     * 以已有令牌签名服务构造侧别校验入口。
     *
     * @param delegate 现有令牌服务，不能为空
     */
    public PortalTokenService(TokenService delegate) {
        if (delegate == null) {
            throw new IllegalArgumentException("令牌服务不能为空");
        }
        this.delegate = delegate;
    }

    /** 返回底层令牌服务引用，供管理端身份提取复用。 */
    public TokenService delegate() {
        return delegate;
    }

    /**
     * 签发用户侧令牌，明确标记侧别与入口编号。
     *
     * @param uid     用户主键
     * @param version 当前令牌版本
     * @param portal  入口编号，仅允许教师端或学生端
     * @return 形如 {@code payload.signature} 的令牌串
     */
    public String issuePortal(String uid, long version, String portal) {
        return delegate.issuePortal(uid, version, validPortal(portal));
    }

    /**
     * 校验签名、有效期与载荷结构，不做侧别限定。
     *
     * @param token 待校验令牌
     * @return 解析后的载荷
     */
    public TokenService.Claims verify(String token) {
        return delegate.verify(token);
    }

    /**
     * 校验令牌是否为指定入口的用户侧令牌。
     *
     * @param token  待校验令牌
     * @param portal 期望入口编号
     * @return 侧别与入口均匹配时返回载荷
     */
    public TokenService.Claims verifyPortal(String token, String portal) {
        TokenService.Claims claims = delegate.verify(token);
        if (!isPortal(claims, portal)) {
            throw ApiError.unauthorized(UNAUTHORIZED);
        }
        return claims;
    }

    /**
     * 校验令牌是否为管理端令牌，拒绝用户侧令牌。
     *
     * @param token 待校验令牌
     * @return 管理端载荷
     */
    public TokenService.Claims verifyAdmin(String token) {
        TokenService.Claims claims = delegate.verify(token);
        if (!isAdmin(claims)) {
            throw ApiError.unauthorized(UNAUTHORIZED);
        }
        return claims;
    }

    /**
     * 判断是否管理端令牌，缺省侧别按管理端处理以兼容历史令牌。
     *
     * @param claims 令牌载荷
     * @return 是管理端令牌返回 {@code true}
     */
    public static boolean isAdmin(TokenService.Claims claims) {
        return claims != null && claims.isAdmin();
    }

    /**
     * 判断是否指定入口的用户侧令牌。
     *
     * @param claims 令牌载荷
     * @param portal 期望入口编号
     * @return 侧别与入口均匹配时返回 {@code true}
     */
    public static boolean isPortal(TokenService.Claims claims, String portal) {
        return claims != null && claims.isPortal(portal);
    }

    /**
     * 校验入口编号，仅接受系统定义的教师端与学生端。
     *
     * @param portal 入口编号
     * @return 规范化后的入口编号
     */
    public static String validPortal(String portal) {
        String value = portal == null ? "" : portal.trim().toLowerCase(Locale.ROOT);
        if (!PORTAL_TEACHER.equals(value) && !PORTAL_STUDENT.equals(value)) {
            throw ApiError.badRequest("入口不存在");
        }
        return value;
    }

    /**
     * 从 Authorization 头提取 Bearer 令牌，缺失或空白时返回 null。
     *
     * @param header Authorization 请求头
     * @return 令牌文本或 {@code null}
     */
    public static String bearer(String header) {
        if (header == null || !header.startsWith("Bearer ")) {
            return null;
        }
        String token = header.substring("Bearer ".length()).trim();
        return token.isEmpty() ? null : token;
    }
}
