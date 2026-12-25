package com.rabbitc.ims.security;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.rabbitc.ims.common.ApiError;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.util.Base64;
import java.util.Map;
import java.util.TreeMap;

/**
 * 无状态 HMAC-SHA256 签名令牌服务，与 Rust 侧 {@code ims_security::token::TokenService} 字节级兼容。
 *
 * <p>令牌形状为 {@code base64url(payload).base64url(HMAC-SHA256(secret, payload))}，
 * 载荷只保存 {@code uid / ver / exp}（用户侧附加 {@code side / portal}），
 * 角色与权限一律在每次请求时从库重建，因此密码修改或退出登录只需递增 {@code tokenVersion} 即可令旧令牌失效。
 * 载荷键按字典序紧凑序列化且 Base64URL 不带填充，与 Rust {@code serde_json::Map} 默认排序一致；
 * 相同密钥、uid、ver、exp 时 Java 与 Rust 生成的令牌完全相同。
 * 原版 Java 按 {@code uid / ver / exp} 插入顺序输出，签名字节序与 Rust 不同，
 * 但 {@link #verify(String)} 直接对原始载荷段验签后再解析 JSON，
 * 因此同时兼容 Rust 与原版 Java 签发的令牌（任意键顺序）。
 */
public final class TokenService {

    /** 校验失败时统一的 401 业务提示，不向客户端暴露解析细节。 */
    private static final String UNAUTHORIZED = "登录状态已失效，请重新登录";
    /** 管理端侧别常量；缺省侧别按管理端处理以兼容历史令牌。 */
    private static final String SIDE_ADMIN = "admin";
    /** 用户侧侧别常量。 */
    private static final String SIDE_PORTAL = "portal";
    /** Base64URL 无填充编码器，与 Rust {@code URL_SAFE_NO_PAD} 一致。 */
    private static final Base64.Encoder URL_ENCODER = Base64.getUrlEncoder().withoutPadding();
    /** Base64URL 解码器。 */
    private static final Base64.Decoder URL_DECODER = Base64.getUrlDecoder();
    /** 按字典序输出键的紧凑 JSON 映射器。 */
    private static final ObjectMapper MAPPER = new ObjectMapper()
        .enable(SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS);

    /** 签名密钥的 UTF-8 字节副本，不进入日志与异常。 */
    private final byte[] secret;
    /** 令牌有效期（秒）。 */
    private final long ttlSeconds;
    /** 用于签发和校验时间的时钟，便于测试注入固定时间。 */
    private final Clock clock;

    /**
     * 以签名密钥和有效小时数构造令牌服务。
     *
     * <p>边界：{@code ttlHours} 小于 1 时按 1 小时处理，乘法溢出时饱和到 {@code Long.MAX_VALUE}；
     * 密钥为空时签发阶段抛出 500 业务异常，校验阶段一律按 401 拒绝。
     *
     * @param secret   签名密钥，由启动配置注入，不得硬编码或写入日志
     * @param ttlHours 令牌有效小时数
     */
    public TokenService(String secret, long ttlHours) {
        this(secret, ttlHours, Clock.systemUTC());
    }

    /**
     * 以签名密钥、有效小时数和显式时钟构造令牌服务。
     *
     * @param secret   签名密钥，由启动配置注入
     * @param ttlHours 令牌有效小时数
     * @param clock    用于读取当前 UTC 秒级时间的时钟，{@code null} 时回退系统时钟
     */
    public TokenService(String secret, long ttlHours, Clock clock) {
        this.secret = secret == null ? new byte[0] : secret.getBytes(StandardCharsets.UTF_8);
        long hours = Math.max(1, ttlHours);
        this.ttlSeconds = hours > Long.MAX_VALUE / 3600 ? Long.MAX_VALUE : hours * 3600;
        this.clock = clock == null ? Clock.systemUTC() : clock;
    }

    /**
     * 签发管理端令牌，载荷仅含 {@code uid / ver / exp} 三字段以兼容现网。
     *
     * @param uid     用户主键
     * @param version 用户当前令牌版本
     * @return 形如 {@code payload.signature} 的令牌串
     */
    public String issue(String uid, long version) {
        return issueWith(uid, version, null, null);
    }

    /**
     * 签发用户侧令牌，明确标记侧别与入口编号，防止跨端口混用。
     *
     * @param uid     用户主键
     * @param version 用户当前令牌版本
     * @param portal  入口编号，例如教师端或学生端
     * @return 形如 {@code payload.signature} 的令牌串
     */
    public String issuePortal(String uid, long version, String portal) {
        return issueWith(uid, version, SIDE_PORTAL, portal);
    }

    /**
     * 校验令牌签名、载荷结构与有效期。
     *
     * <p>边界：格式错误、填充非法、签名不符、载荷缺失必填字段、uid 为空或已过期（{@code exp < 当前秒}）
     * 均抛出 401 {@code ApiError}。版本一致性由业务层按数据库 {@code tokenVersion} 另行核对，
     * 或使用 {@link #verify(String, long)} 一步完成。
     *
     * @param token 待校验的令牌串
     * @return 解析后的载荷
     */
    public Claims verify(String token) {
        if (token == null) {
            throw ApiError.unauthorized(UNAUTHORIZED);
        }
        // ---- 拆分并校验编码 ----
        String[] parts = token.split("\\.", -1);
        if (parts.length != 2 || parts[0].isEmpty() || parts[1].isEmpty()
            || parts[0].indexOf('=') >= 0 || parts[1].indexOf('=') >= 0) {
            throw ApiError.unauthorized(UNAUTHORIZED);
        }
        // ---- 先验签后解析 ----
        if (!verifyRaw(parts[0], parts[1])) {
            throw ApiError.unauthorized(UNAUTHORIZED);
        }
        byte[] raw;
        try {
            raw = URL_DECODER.decode(parts[0]);
        } catch (IllegalArgumentException e) {
            throw ApiError.unauthorized(UNAUTHORIZED);
        }
        JsonNode node;
        try {
            node = MAPPER.readTree(raw);
        } catch (Exception e) {
            throw ApiError.unauthorized(UNAUTHORIZED);
        }
        if (node == null || !node.isObject()) {
            throw ApiError.unauthorized(UNAUTHORIZED);
        }
        JsonNode uidNode = node.get("uid");
        JsonNode verNode = node.get("ver");
        JsonNode expNode = node.get("exp");
        if (uidNode == null || !uidNode.isTextual() || uidNode.asText().isEmpty()
            || verNode == null || !verNode.isIntegralNumber()
            || expNode == null || !expNode.isIntegralNumber()) {
            throw ApiError.unauthorized(UNAUTHORIZED);
        }
        // ---- 有效期与侧别 ----
        long exp = expNode.asLong();
        if (exp < clock.instant().getEpochSecond()) {
            throw ApiError.unauthorized(UNAUTHORIZED);
        }
        return new Claims(
            uidNode.asText(),
            verNode.asLong(),
            exp,
            textOrNull(node, "side"),
            textOrNull(node, "portal")
        );
    }

    /**
     * 校验令牌签名、有效期以及令牌版本是否与数据库当前版本一致。
     *
     * @param token           待校验的令牌串
     * @param expectedVersion 数据库中当前的令牌版本
     * @return 解析后的载荷
     */
    public Claims verify(String token, long expectedVersion) {
        Claims claims = verify(token);
        if (claims.ver() != expectedVersion) {
            throw ApiError.unauthorized(UNAUTHORIZED);
        }
        return claims;
    }

    /**
     * 计算已编码载荷的 HMAC-SHA256 签名，返回 Base64URL 无填充串。
     *
     * <p>供跨语言联调或外部工具验签复用；密钥为空时直接抛 500 业务异常，避免签发无效凭据。
     *
     * @param encodedPayload 已 Base64URL 编码的载荷段
     * @return Base64URL 无填充签名串
     */
    public String sign(String encodedPayload) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            return URL_ENCODER.encodeToString(mac.doFinal(encodedPayload.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw ApiError.internal("签名密钥不可用");
        }
    }

    /**
     * 以恒定时间比较校验给定载荷段与签名段是否匹配。
     *
     * <p>不负责解析载荷或检查过期，供 {@link #verify(String)} 及自定义流程复用；
     * 密钥为空、签名段非合法 Base64URL 或长度不符时均返回 {@code false}。
     *
     * @param encodedPayload   已 Base64URL 编码的载荷段
     * @param encodedSignature 已 Base64URL 编码的签名段
     * @return 签名匹配返回 {@code true}
     */
    public boolean verifyRaw(String encodedPayload, String encodedSignature) {
        if (secret.length == 0 || encodedPayload == null || encodedSignature == null
            || encodedSignature.indexOf('=') >= 0) {
            return false;
        }
        try {
            byte[] actual = URL_DECODER.decode(encodedSignature);
            byte[] expected = URL_DECODER.decode(sign(encodedPayload));
            return MessageDigest.isEqual(expected, actual);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    /**
     * 判断载荷是否属于管理端；缺省 {@code side} 按管理端处理以兼容历史令牌。
     *
     * @param claims 令牌载荷
     * @return 管理端令牌返回 {@code true}
     */
    public static boolean isAdmin(Claims claims) {
        return claims != null && claims.isAdmin();
    }

    /**
     * 判断载荷是否属于指定入口的用户侧令牌。
     *
     * @param claims 令牌载荷
     * @param portal 期望的入口编号
     * @return 侧别与入口均匹配时返回 {@code true}
     */
    public static boolean isPortal(Claims claims, String portal) {
        return claims != null && claims.isPortal(portal);
    }

    // ---- 载荷组装与解析 ----

    /**
     * 组装载荷并签名，键按字典序排列以匹配 Rust {@code serde_json::Map} 输出。
     *
     * @param uid     用户主键
     * @param version 用户当前令牌版本
     * @param side    侧别，管理端传 {@code null}
     * @param portal  入口编号，管理端传 {@code null}
     * @return 完整令牌串
     */
    private String issueWith(String uid, long version, String side, String portal) {
        long now = clock.instant().getEpochSecond();
        long exp = now > Long.MAX_VALUE - ttlSeconds ? Long.MAX_VALUE : now + ttlSeconds;
        Map<String, Object> payload = new TreeMap<>();
        payload.put("uid", uid == null ? "" : uid);
        payload.put("ver", version);
        payload.put("exp", exp);
        if (side != null) {
            payload.put("side", side);
        }
        if (portal != null) {
            payload.put("portal", portal);
        }
        try {
            String encoded = URL_ENCODER.encodeToString(MAPPER.writeValueAsString(payload)
                .getBytes(StandardCharsets.UTF_8));
            return encoded + "." + sign(encoded);
        } catch (Exception e) {
            throw ApiError.internal("令牌签发失败");
        }
    }

    /**
     * 读取可选文本字段，非文本或缺失时返回 {@code null}。
     *
     * @param node 载荷 JSON 对象
     * @param key  字段名
     * @return 字段文本或 {@code null}
     */
    private static String textOrNull(JsonNode node, String key) {
        JsonNode value = node.get(key);
        return value != null && value.isTextual() ? value.asText() : null;
    }

    /**
     * 令牌载荷；管理端仅含 {@code uid / ver / exp}，用户侧额外标记 {@code side / portal}。
     *
     * @param uid    用户主键
     * @param ver    签发时的令牌版本，需与数据库当前版本一致
     * @param exp    过期时间（UTC 秒级时间戳）
     * @param side   侧别，{@code null} 或 {@code admin} 表示管理端
     * @param portal 用户侧入口编号，管理端为 {@code null}
     */
    public record Claims(String uid, long ver, long exp, String side, String portal) {

        /**
         * 规范化载荷，避免空主键在后续流程中被误当作已认证身份。
         *
         * @param uid    用户主键
         * @param ver    令牌版本
         * @param exp    过期时间（UTC 秒级时间戳）
         * @param side   侧别
         * @param portal 入口编号
         */
        public Claims {
            uid = uid == null ? "" : uid;
        }

        /** 是否管理端令牌，缺省侧别按管理端处理以兼容历史令牌。 */
        public boolean isAdmin() {
            return side == null || SIDE_ADMIN.equals(side);
        }

        /**
         * 是否为指定入口的用户侧令牌。
         *
         * @param portal 期望的入口编号
         * @return 侧别为 {@code portal} 且入口编号匹配时返回 {@code true}
         */
        public boolean isPortal(String portal) {
            return SIDE_PORTAL.equals(side) && portal != null && portal.equals(this.portal);
        }
    }
}
