package com.rabbitc.ims.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.rabbitc.ims.common.ApiError;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import org.junit.jupiter.api.Test;

/** 令牌签发、验签、过期、版本与权限字段的单元测试。 */
class TokenServiceTest {

    /** 仅用于单元测试的合成密钥，不与任何真实部署相同。 */
    private static final String TEST_SECRET = "unit-test-signing-secret-only";
    /** 固定签发时刻，保证载荷与断言可重复。 */
    private static final long ISSUED_AT = 1_700_000_000L;

    /** 验证管理端令牌载荷格式与 Rust 侧字节级一致。 */
    @Test
    void issueAndVerifyAdminToken() throws Exception {
        TokenService service = new TokenService(TEST_SECRET, 12, fixedClock(ISSUED_AT));
        String token = service.issue("user-alpha", 3);
        String[] parts = token.split("\\.", -1);
        assertEquals(2, parts.length);

        String payload = new String(Base64.getUrlDecoder().decode(parts[0]), StandardCharsets.UTF_8);
        assertEquals("{\"exp\":1700043200,\"uid\":\"user-alpha\",\"ver\":3}", payload);

        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(TEST_SECRET.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        String expectedSignature = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(mac.doFinal(parts[0].getBytes(StandardCharsets.UTF_8)));
        assertEquals(expectedSignature, parts[1]);

        TokenService.Claims claims = service.verify(token);
        assertEquals("user-alpha", claims.uid());
        assertEquals(3, claims.ver());
        assertEquals(ISSUED_AT + 12 * 3600, claims.exp());
        assertNull(claims.side());
        assertNull(claims.portal());
        assertTrue(claims.isAdmin());
        assertFalse(claims.isPortal("student"));
    }

    /** 验证用户侧令牌保留侧别与入口，且不被视为管理端。 */
    @Test
    void portalTokenKeepsSideAndEntry() {
        TokenService service = new TokenService(TEST_SECRET, 12, fixedClock(ISSUED_AT));
        String token = service.issuePortal("user-beta", 5, "teacher");
        TokenService.Claims claims = service.verify(token);
        assertEquals("user-beta", claims.uid());
        assertEquals(5, claims.ver());
        assertEquals("portal", claims.side());
        assertEquals("teacher", claims.portal());
        assertTrue(claims.isPortal("teacher"));
        assertFalse(claims.isPortal("student"));
        assertFalse(claims.isAdmin());
        assertFalse(TokenService.isAdmin(claims));
        assertTrue(TokenService.isPortal(claims, "teacher"));
    }

    /** 验证校验阶段同时接受原版 Java 键顺序的载荷。 */
    @Test
    void verifyAcceptsLegacyJavaKeyOrder() throws Exception {
        TokenService service = new TokenService(TEST_SECRET, 12, fixedClock(ISSUED_AT));
        ObjectNode payload = new ObjectMapper().createObjectNode();
        payload.put("uid", "user-alpha");
        payload.put("ver", 3);
        payload.put("exp", ISSUED_AT + 12 * 3600);
        String encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payload.toString().getBytes(StandardCharsets.UTF_8));
        String token = encoded + "." + service.sign(encoded);
        assertNotEqualRustOrder(payload.toString());
        TokenService.Claims claims = service.verify(token, 3);
        assertEquals("user-alpha", claims.uid());
        assertEquals(3, claims.ver());
    }

    /** 验证篡改载荷、篡改签名与非法格式均被 401 拒绝。 */
    @Test
    void tamperedAndMalformedTokensRejected() {
        TokenService service = new TokenService(TEST_SECRET, 12, fixedClock(ISSUED_AT));
        String token = service.issue("user-alpha", 3);
        String[] parts = token.split("\\.", -1);
        assertUnauthorized(() -> service.verify(token + "x"));
        assertUnauthorized(() -> service.verify("bad.token"));
        assertUnauthorized(() -> service.verify(null));
        assertUnauthorized(() -> service.verify(""));
        assertUnauthorized(() -> service.verify(alterLastChar(parts[0]) + "." + parts[1]));
        assertUnauthorized(() -> service.verify(parts[0] + "." + alterLastChar(parts[1])));
        assertUnauthorized(() -> service.verify(parts[0] + "." + parts[1] + "="));
        assertUnauthorized(() -> new TokenService("different-test-secret", 12, fixedClock(ISSUED_AT)).verify(token));
    }

    /** 验证过期边界与 Rust 侧一致：exp 等于当前秒仍有效，小于当前秒即拒绝。 */
    @Test
    void expiredTokenRejected() {
        TokenService issuer = new TokenService(TEST_SECRET, 1, fixedClock(ISSUED_AT));
        String token = issuer.issue("user-alpha", 3);
        assertNotNull(issuer.verify(token));
        TokenService atBoundary = new TokenService(TEST_SECRET, 1, fixedClock(ISSUED_AT + 3600));
        assertNotNull(atBoundary.verify(token));
        TokenService afterExpiry = new TokenService(TEST_SECRET, 1, fixedClock(ISSUED_AT + 3601));
        assertUnauthorized(() -> afterExpiry.verify(token));
    }

    /** 验证版本不匹配被 401 拒绝，版本一致时通过。 */
    @Test
    void versionMismatchRejected() {
        TokenService service = new TokenService(TEST_SECRET, 12, fixedClock(ISSUED_AT));
        String token = service.issue("user-alpha", 3);
        assertEquals(3, service.verify(token, 3).ver());
        assertUnauthorized(() -> service.verify(token, 2));
        assertUnauthorized(() -> service.verify(token, 4));
    }

    /** 验证 sign / verifyRaw 辅助方法与空密钥边界。 */
    @Test
    void signAndVerifyRawHelpers() {
        TokenService service = new TokenService(TEST_SECRET, 12, fixedClock(ISSUED_AT));
        String token = service.issue("user-alpha", 3);
        String payload = token.substring(0, token.indexOf('.'));
        String signature = token.substring(token.indexOf('.') + 1);
        assertTrue(service.verifyRaw(payload, signature));
        assertFalse(service.verifyRaw(payload, alterLastChar(signature)));
        assertFalse(service.verifyRaw("malformed!", signature));
        assertFalse(service.verifyRaw(payload, "bad-signature"));

        TokenService emptySecret = new TokenService("", 12, fixedClock(ISSUED_AT));
        assertFalse(emptySecret.verifyRaw(payload, signature));
        assertUnauthorized(() -> emptySecret.verify(token));
        ApiError issueError = assertThrows(ApiError.class, () -> emptySecret.issue("user-alpha", 3));
        assertEquals(500, issueError.status());
    }

    /** 验证必填字段缺失时拒绝。 */
    @Test
    void missingRequiredFieldsRejected() throws Exception {
        TokenService service = new TokenService(TEST_SECRET, 12, fixedClock(ISSUED_AT));
        String encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString("{\"ver\":3,\"exp\":1700043200}".getBytes(StandardCharsets.UTF_8));
        assertUnauthorized(() -> service.verify(encoded + "." + service.sign(encoded)));
    }

    /** 断言调用抛出统一的 401 业务异常。 */
    private static void assertUnauthorized(Runnable action) {
        ApiError error = assertThrows(ApiError.class, action::run);
        assertEquals(401, error.status());
        assertEquals("登录状态已失效，请重新登录", error.getMessage());
    }

    /** 构造固定时间的 UTC 时钟。 */
    private static Clock fixedClock(long epochSeconds) {
        return Clock.fixed(Instant.ofEpochSecond(epochSeconds), ZoneOffset.UTC);
    }

    /** 替换字符串最后一个字符，制造最小篡改。 */
    private static String alterLastChar(String value) {
        char last = value.charAt(value.length() - 1);
        return value.substring(0, value.length() - 1) + (last == 'A' ? 'B' : 'A');
    }

    /** 确认原版 Java 键顺序与 Rust 键顺序确实不同。 */
    private static void assertNotEqualRustOrder(String legacyPayload) {
        assertFalse(legacyPayload.startsWith("{\"exp\""));
    }
}
