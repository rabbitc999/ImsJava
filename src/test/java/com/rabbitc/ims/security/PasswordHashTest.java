package com.rabbitc.ims.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.util.Base64;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import org.junit.jupiter.api.Test;

/** 密码散列格式、校验与升级判定的单元测试。 */
class PasswordHashTest {

    /** 验证散列格式与 Rust 侧 PBKDF2 派生的字节级一致性。 */
    @Test
    void hashFormatMatchesRustDerivation() throws Exception {
        String raw = "synthetic-passphrase-for-test";
        String stored = PasswordHash.hash(raw);
        String[] parts = stored.split("\\$", -1);
        assertEquals(4, parts.length);
        assertEquals("pbkdf2", parts[0]);
        assertEquals(String.valueOf(PasswordHash.ITERATIONS), parts[1]);
        byte[] salt = Base64.getDecoder().decode(parts[2]);
        byte[] expected = Base64.getDecoder().decode(parts[3]);
        assertEquals(PasswordHash.SALT_BYTES, salt.length);
        assertEquals(PasswordHash.KEY_LENGTH, expected.length);

        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(raw.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] u = mac.doFinal(concat(salt, new byte[] {0, 0, 0, 1}));
        byte[] derived = u.clone();
        for (int i = 1; i < PasswordHash.ITERATIONS; i++) {
            mac.update(u);
            u = mac.doFinal();
            for (int j = 0; j < derived.length; j++) {
                derived[j] ^= u[j];
            }
        }
        assertEquals(Base64.getEncoder().encodeToString(derived), parts[3]);
        assertTrue(PasswordHash.verify(raw, stored));
        assertFalse(PasswordHash.needsUpgrade(stored));
    }

    /** 验证同一密码两次加盐结果不同，且均可校验通过。 */
    @Test
    void randomSaltPerHash() {
        String raw = "another-test-password";
        String first = PasswordHash.hash(raw);
        String second = PasswordHash.hash(raw);
        assertNotEquals(first, second);
        assertTrue(PasswordHash.verify(raw, first));
        assertTrue(PasswordHash.verify(raw, second));
    }

    /** 验证错误密码与损坏格式均返回 false。 */
    @Test
    void wrongPasswordAndMalformedHashRejected() {
        String stored = PasswordHash.hash("correct-test-password");
        assertFalse(PasswordHash.verify("incorrect-test-password", stored));
        assertFalse(PasswordHash.verify("correct-test-password", "pbkdf2$0$AAAA$AAAA"));
        assertFalse(PasswordHash.verify("correct-test-password", "pbkdf2$10000001$AAAA$AAAA"));
        assertFalse(PasswordHash.verify("correct-test-password", "pbkdf2$210000$bad!salt$AAAA"));
        assertFalse(PasswordHash.verify("correct-test-password", "plain-text-hash"));
        assertFalse(PasswordHash.verify("", stored));
    }

    /** 验证空密码返回空串，且仅空密码与未设密状态匹配。 */
    @Test
    void emptyPasswordMeansUnset() {
        assertEquals("", PasswordHash.hash(""));
        assertEquals("", PasswordHash.hash(null));
        assertTrue(PasswordHash.verify("", ""));
        assertTrue(PasswordHash.verify(null, ""));
        assertFalse(PasswordHash.verify("non-empty-password", ""));
        assertTrue(PasswordHash.needsUpgrade(""));
    }

    /** 验证旧迭代次数的散列可校验且被标记为需要升级。 */
    @Test
    void legacyIterationsNeedUpgrade() throws Exception {
        String raw = "legacy-test-password";
        byte[] salt = new byte[PasswordHash.SALT_BYTES];
        for (int i = 0; i < salt.length; i++) {
            salt[i] = (byte) i;
        }
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(raw.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        byte[] u = mac.doFinal(concat(salt, new byte[] {0, 0, 0, 1}));
        byte[] derived = u.clone();
        for (int i = 1; i < 1000; i++) {
            mac.update(u);
            u = mac.doFinal();
            for (int j = 0; j < derived.length; j++) {
                derived[j] ^= u[j];
            }
        }
        String legacy = "pbkdf2$1000$" + Base64.getEncoder().encodeToString(salt)
            + "$" + Base64.getEncoder().encodeToString(derived);
        assertTrue(PasswordHash.needsUpgrade(legacy));
        assertTrue(PasswordHash.verify(raw, legacy));
    }

    /** 验证非空密码与 JDK PBKDF2WithHmacSHA256（原版 Java 口径）派生字节完全一致。 */
    @Test
    void matchesOriginalJavaPbeKeyDerivation() throws Exception {
        String raw = "aligned-with-original-java";
        String stored = PasswordHash.hash(raw);
        String[] parts = stored.split("\\$", -1);
        byte[] salt = Base64.getDecoder().decode(parts[2]);
        byte[] jdkDerived = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            .generateSecret(new PBEKeySpec(raw.toCharArray(), salt, PasswordHash.ITERATIONS, 256))
            .getEncoded();
        assertEquals(Base64.getEncoder().encodeToString(jdkDerived), parts[3]);
    }

    /** 拼接两个字节数组。 */
    private static byte[] concat(byte[] left, byte[] right) {
        byte[] out = new byte[left.length + right.length];
        System.arraycopy(left, 0, out, 0, left.length);
        System.arraycopy(right, 0, out, left.length, right.length);
        return out;
    }
}
