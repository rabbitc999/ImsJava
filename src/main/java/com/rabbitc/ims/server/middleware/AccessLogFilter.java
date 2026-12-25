package com.rabbitc.ims.server.middleware;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;

/**
 * HTTP 访问日志过滤器：仅记录方法、路径、状态码、耗时与来源地址。
 *
 * <p>严禁记录请求头集合、查询串、请求体、令牌或任何凭据；路径与来源地址做换行清洗，
 * 防止日志注入。日志按状态码级别分流：500 及以上记 error，400 及以上记 warn，其余记 info。
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AccessLogFilter extends OncePerRequestFilter {

    /** 访问日志专用日志器，便于单独采集与级别控制。 */
    private static final Logger LOG = LoggerFactory.getLogger("ims_http");

    /** 创建访问日志过滤器。 */
    public AccessLogFilter() {}

    /**
     * 记录一次请求并原样放行；不修改请求或响应内容。
     *
     * @param request  当前请求
     * @param response 当前响应
     * @param chain    后续过滤与处理链
     * @throws ServletException 后续链路抛出容器异常时透传
     * @throws IOException      后续链路抛出读写异常时透传
     */
    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
                                    FilterChain chain) throws ServletException, IOException {
        // ---- 段落：采集最小必要字段 ----
        String method = safeToken(request.getMethod());
        String path = cleanPath(request.getRequestURI());
        String source = clientAddress(request);
        long started = System.nanoTime();
        // ---- 段落：放行并按级别输出 ----
        try {
            chain.doFilter(request, response);
        } finally {
            long elapsedMillis = Math.max(0L, (System.nanoTime() - started) / 1_000_000L);
            String line = formatLine(method, path, response.getStatus(), elapsedMillis, source);
            int status = response.getStatus();
            if (status >= 500) {
                LOG.error("{}", line);
            } else if (status >= 400) {
                LOG.warn("{}", line);
            } else {
                LOG.info("{}", line);
            }
        }
    }

    /**
     * 格式化单行访问日志，供过滤器与单元测试复用。
     *
     * @param method        请求方法
     * @param path          不含查询串的请求路径
     * @param status        响应状态码
     * @param elapsedMillis 处理耗时（毫秒）
     * @param source        来源地址
     * @return 单行日志文本
     */
    public static String formatLine(String method, String path, int status,
                                    long elapsedMillis, String source) {
        return "[ims] " + safeToken(method) + " " + cleanPath(path) + " "
                + status + " " + Math.max(0L, elapsedMillis) + "ms " + safeToken(source);
    }

    /**
     * 提取来源地址：优先取转发链首项，其次取真实地址，最后取远端地址。
     *
     * @param request 当前请求
     * @return 来源地址文本，无法获取时返回 "-"
     */
    public static String clientAddress(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            String first = forwarded.split(",", 2)[0].trim();
            if (!first.isEmpty()) {
                return safeToken(first);
            }
        }
        String real = request.getHeader("X-Real-IP");
        if (real != null && !real.isBlank()) {
            return safeToken(real.trim());
        }
        return request.getRemoteAddr() == null ? "-" : safeToken(request.getRemoteAddr());
    }

    /** 去掉查询串并清洗换行符，避免查询参数或换行进入访问日志。 */
    private static String cleanPath(String uri) {
        if (uri == null) {
            return "-";
        }
        int query = uri.indexOf('?');
        return safeToken(query >= 0 ? uri.substring(0, query) : uri);
    }

    /** 移除控制字符，防止单条日志被拆分成多行。 */
    private static String safeToken(String text) {
        if (text == null || text.isEmpty()) {
            return "-";
        }
        return text.replaceAll("[\\r\\n\\t]", " ");
    }
}
