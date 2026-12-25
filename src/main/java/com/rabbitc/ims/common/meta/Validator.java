package com.rabbitc.ims.common.meta;

/**
 * 字段级校验规则，来自模型声明；提示语采用中文业务口径。
 */
public final class Validator {

    /** 是否必填。 */
    public final boolean notNull;
    /** 必填提示语。 */
    public final String notNullMsg;
    /** 最小值或最小长度，0 表示不限制。 */
    public final int min;
    /** 最大值或最大长度，0 或 Integer.MAX_VALUE 表示不限制。 */
    public final int max;
    /** 长度或范围提示语。 */
    public final String lengthMsg;
    /** 正则表达式，仅用于白名单字段校验。 */
    public final String pattern;
    /** 正则不匹配提示语。 */
    public final String patternMsg;

    /** 无校验规则的共享实例。 */
    public static final Validator NONE = new Validator(false, null, 0, 0, null, null, null);

    /**
     * 构造校验规则。
     *
     * @param notNull 是否必填
     * @param notNullMsg 必填提示语
     * @param min 最小值或最小长度
     * @param max 最大值或最大长度
     * @param lengthMsg 长度或范围提示语
     * @param pattern 正则表达式
     * @param patternMsg 正则不匹配提示语
     */
    public Validator(boolean notNull, String notNullMsg, int min, int max,
                     String lengthMsg, String pattern, String patternMsg) {
        this.notNull = notNull;
        this.notNullMsg = notNullMsg;
        this.min = min;
        this.max = max;
        this.lengthMsg = lengthMsg;
        this.pattern = pattern;
        this.patternMsg = patternMsg;
    }

    /** 取声明的有限长度，未声明时返回 0。 */
    public int maxLength() {
        return max > 0 && max < Integer.MAX_VALUE ? max : 0;
    }
}
