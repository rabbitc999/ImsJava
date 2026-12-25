package com.rabbitc.ims.common.util;

import java.util.UUID;

/**
 * 敏感信息脱敏与标识生成工具：日志与提示语中不得回显密钥、令牌或密码。
 */
public final class Redact {

    /** 工具类不允许实例化。 */
    private Redact() {}

    /**
     * 生成 UUID v4 文本主键，与现网物理列 VARCHAR(255) 口径一致。
     *
     * @return 36 字符 UUID 文本
     */
    public static String uuidV4() {
        return UUID.randomUUID().toString();
    }

    /**
     * 脱敏外部服务异常文本，避免凭据、令牌或连接串进入日志。
     *
     * @param text 原始异常文本
     * @return 脱敏后的文本
     */
    public static String redact(String text) {
        if (text == null) {
            return "";
        }
        String out = text.replaceAll("(?i)(password|secret|token|authorization|apikey|api_key)\\s*[:=]\\s*\\S+", "$1=***");
        out = out.replaceAll("(postgres|postgresql|mysql|redis|amqp)://[^\\s/]+@", "$1://***@");
        return out;
    }
}
