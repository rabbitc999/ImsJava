package com.rabbitc.ims.security;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;

/**
 * 密码单向散列工具，与 Rust 侧 {@code ims_security::password::PasswordHasher} 格式与口径完全一致。
 *
 * <p>存储格式为 {@code pbkdf2$迭代次数$Base64盐$Base64散列}，其中盐为 16 字节随机数、派生密钥为 32 字节、
 * 算法为 PBKDF2-HMAC-SHA256、当前迭代次数为 210000；迭代次数随记录保存，以便登录成功时静默升级旧哈希。
 * 使用 JDK 自带 {@link Mac} 手工实现 PBKDF2 而不使用 {@code PBEKeySpec}，
 * 原因是后者拒绝空密码字符数组，而本方法需要能够覆盖空密码的边界口径。
 */
public final class PasswordHash {

    /** 当前迭代次数，与 OWASP 对 PBKDF2-SHA256 的推荐值及 Rust 侧一致。 */
    public static final int ITERATIONS = 210_000;
    /** 派生密钥长度（字节）。 */
    public static final int KEY_LENGTH = 32;
    /** 随机盐长度（字节）。 */
    public static final int SALT_BYTES = 16;
    /** 校验时允许的最大迭代次数，防止恶意记录造成拒绝服务。 */
    private static final int MAX_ITERATIONS = 10_000_000;
    /** 散列格式前缀。 */
    private static final String PREFIX = "pbkdf2";
    /** 分隔符。 */
    private static final String SEPARATOR = "\\$";

    /** 线程安全的密码学随机数发生器，为每名用户生成独立盐。 */
    private static final SecureRandom RANDOM = new SecureRandom();
    /** 标准 Base64 编码器，与 Rust {@code base64::STANDARD} 一致。 */
    private static final Base64.Encoder ENCODER = Base64.getEncoder();
    /** 标准 Base64 解码器。 */
    private static final Base64.Decoder DECODER = Base64.getDecoder();

    /** 工具类不允许实例化。 */
    private PasswordHash() {}

    /**
     * 用每用户随机盐生成密码散列，相同明文每次结果不同。
     *
     * <p>边界：{@code null} 或空串返回空串，用于表示「尚未设密」的首次设密口径；
     * 此时不生成任何散列，调用方在业务层另行约束新密码强度。
     *
     * @param raw 明文密码
     * @return {@code pbkdf2$迭代次数$Base64盐$Base64散列}，空密码时返回空串
     */
    public static String hash(String raw) {
        if (raw == null || raw.isEmpty()) {
            return "";
        }
        // ---- 生成随机盐并派生 ----
        byte[] salt = new byte[SALT_BYTES];
        RANDOM.nextBytes(salt);
        byte[] derived = derive(raw, salt, ITERATIONS);
        return PREFIX + "$" + ITERATIONS + "$" + ENCODER.encodeToString(salt) + "$" + ENCODER.encodeToString(derived);
    }

    /**
     * 以恒定时间比较校验明文密码与已存散列。
     *
     * <p>边界：格式损坏、迭代次数越界、盐或散列不是合法 Base64 时一律返回 {@code false}；
     * 已存散列为空串时，仅空密码返回 {@code true}（与 {@link #hash(String)} 的空密码口径互逆），
     * 从而保证对已设密账号空密码永不通过。
     *
     * @param raw     明文密码，{@code null} 视作空密码
     * @param stored  数据库中的散列串
     * @return 匹配返回 {@code true}，否则返回 {@code false}
     */
    public static boolean verify(String raw, String stored) {
        String password = raw == null ? "" : raw;
        if (stored == null || stored.isEmpty()) {
            return password.isEmpty();
        }
        // ---- 解析并校验存储格式 ----
        String[] parts = stored.split(SEPARATOR, -1);
        if (parts.length != 4 || !PREFIX.equals(parts[0])) {
            return false;
        }
        int iterations;
        try {
            iterations = Integer.parseInt(parts[1]);
        } catch (NumberFormatException e) {
            return false;
        }
        if (iterations <= 0 || iterations > MAX_ITERATIONS) {
            return false;
        }
        byte[] salt;
        byte[] expected;
        try {
            salt = DECODER.decode(parts[2]);
            expected = DECODER.decode(parts[3]);
        } catch (IllegalArgumentException e) {
            return false;
        }
        // ---- 派生并恒定时间比较 ----
        byte[] actual = derive(password, salt, iterations);
        return MessageDigest.isEqual(expected, actual);
    }

    /**
     * 判断已存散列是否使用的旧参数，需要在登录成功后静默升级。
     *
     * <p>格式损坏或迭代次数非法时返回 {@code true}，促使调用方以当前参数重新散列。
     *
     * @param stored 数据库中的散列串
     * @return 迭代次数低于 {@link #ITERATIONS} 或格式非法时返回 {@code true}
     */
    public static boolean needsUpgrade(String stored) {
        if (stored == null || stored.isEmpty()) {
            return true;
        }
        String[] parts = stored.split(SEPARATOR, -1);
        if (parts.length != 4 || !PREFIX.equals(parts[0])) {
            return true;
        }
        try {
            return Integer.parseInt(parts[1]) < ITERATIONS;
        } catch (NumberFormatException e) {
            return true;
        }
    }

    // ---- 派生 ----

    /**
     * 执行 RFC 2898 定义的 PBKDF2-HMAC-SHA256，输出固定 32 字节密钥。
     *
     * <p>直接基于 {@link Mac} 迭代，避免 {@code PBEKeySpec} 对空密码的限制，
     * 与 Rust 侧 {@code pbkdf2_hmac::<Sha256>} 字节级等价。
     *
     * @param password   明文密码
     * @param salt       随机盐
     * @param iterations 迭代次数，调用方需保证为正数且不超过上限
     * @return 派生密钥字节数组
     */
    private static byte[] derive(String password, byte[] salt, int iterations) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            byte[] keyBytes = password.getBytes(StandardCharsets.UTF_8);
            // SecretKeySpec 拒绝零长密钥；HMAC 会把密钥补零到分组长度，单字节 0 与空密钥等价。
            mac.init(new SecretKeySpec(keyBytes.length == 0 ? new byte[1] : keyBytes, "HmacSHA256"));
            byte[] out = new byte[KEY_LENGTH];
            int hmacLength = 32;
            int blocks = (KEY_LENGTH + hmacLength - 1) / hmacLength;
            for (int block = 1; block <= blocks; block++) {
                mac.update(salt);
                mac.update(new byte[] {
                    (byte) (block >>> 24), (byte) (block >>> 16), (byte) (block >>> 8), (byte) block
                });
                byte[] u = mac.doFinal();
                int offset = (block - 1) * hmacLength;
                int length = Math.min(hmacLength, KEY_LENGTH - offset);
                System.arraycopy(u, 0, out, offset, length);
                for (int i = 1; i < iterations; i++) {
                    mac.update(u);
                    u = mac.doFinal();
                    for (int j = 0; j < length; j++) {
                        out[offset + j] ^= u[j];
                    }
                }
            }
            return out;
        } catch (Exception e) {
            throw new IllegalStateException("PBKDF2 派生不可用", e);
        }
    }
}
