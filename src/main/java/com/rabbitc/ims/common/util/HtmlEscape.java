package com.rabbitc.ims.common.util;

/**
 * HTML 文本转义工具：所有渲染进页面的动态文案都需经过本类处理，避免结构破坏与跨站脚本。
 */
public final class HtmlEscape {

    /** 工具类不允许实例化。 */
    private HtmlEscape() {}

    /**
     * 转义 HTML 特殊字符。
     *
     * @param text 原始文案
     * @return 转义后的安全文案，null 按空字符串处理
     */
    public static String escape(String text) {
        if (text == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(text.length());
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            switch (ch) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(ch);
            }
        }
        return out.toString();
    }
}
