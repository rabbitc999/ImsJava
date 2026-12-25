package com.rabbitc.ims.server.middleware;

import com.rabbitc.ims.common.util.HtmlEscape;
import com.rabbitc.ims.server.config.AppConfig;
import com.moandjiezana.toml.Toml;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.MediaTypeFactory;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 静态资源托管与单页回落：单实例按分区提供三端页面，并在根页渲染身份选择页。
 *
 * <p>安全边界：未匹配的接口路径一律返回业务 404；静态路径逐段校验，拒绝上级目录、
 * 绝对路径与空字节；所有渲染进选择页的文案均经过 HTML 转义；找不到文件时回落到
 * 对应目录的 index.html，全部失败时返回业务 404。
 */
@Component
public class StaticResourceHandler implements HandlerInterceptor, WebMvcConfigurer {

    /** 内部日志器，仅记录非敏感静态资源诊断信息。 */
    private static final Logger LOG = LoggerFactory.getLogger(StaticResourceHandler.class);

    /** 业务 404 响应体，与统一错误形状一致。 */
    private static final String NOT_FOUND_JSON = "{\"message\":\""
            + ApiExceptionHandler.NOT_FOUND_MESSAGE + "\",\"status\":404}";

    /** 防止浏览器猜测文件类型的响应头名称。 */
    private static final String NOSNIFF_HEADER = "X-Content-Type-Options";

    /** 默认文案表，在语言包缺失时保证身份选择页仍可正常展示。 */
    private static final Map<String, String> DEFAULT_STRINGS = defaultStrings();

    /** 全局配置实例。 */
    private final AppConfig config;

    /** 工作目录基准，用于解析相对静态目录与语言包目录。 */
    private final Path baseDir;

    /** 注入或测试传入的身份选择页文案表。 */
    private final Map<String, String> strings;

    /**
     * 按装配配置创建静态资源处理器。
     *
     * @param config 全局配置
     */
    @Autowired
    public StaticResourceHandler(AppConfig config) {
        this(config, Path.of("").toAbsolutePath().normalize(), null);
    }

    /**
     * 按显式基准目录与文案表创建处理器，便于隔离测试。
     *
     * @param config     全局配置
     * @param baseDir    相对路径解析基准目录
     * @param strings    身份选择页文案表；为 null 时从语言包目录加载
     */
    public StaticResourceHandler(AppConfig config, Path baseDir, Map<String, String> strings) {
        this.config = config;
        this.baseDir = baseDir == null ? Path.of("").toAbsolutePath().normalize()
                : baseDir.toAbsolutePath().normalize();
        this.strings = strings == null ? loadStrings(config, this.baseDir) : Map.copyOf(strings);
    }

    /**
     * 注册为全局拦截器，覆盖所有进入装配层的请求。
     *
     * @param registry Spring 拦截器注册表
     */
    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(this).addPathPatterns("/**");
    }

    /**
     * 分发请求：已匹配业务接口直接放行，其余按接口 404、身份选择页或静态资源处理。
     *
     * @param request  当前请求
     * @param response 当前响应
     * @param handler  已映射的处理器
     * @return 已处理返回 false，放行返回 true
     * @throws IOException 写出响应失败时抛出
     */
    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response,
                             Object handler) throws IOException {
        String path = requestPath(request);
        // ---- 段落：业务接口与未匹配接口 ----
        boolean apiPath = path.equals("/api") || path.startsWith("/api/");
        if (handler instanceof HandlerMethod) {
            return true;
        }
        if (apiPath) {
            writeNotFound(response);
            return false;
        }
        // ---- 段落：身份选择页、静态文件与回落 ----
        ResponseEntity<byte[]> result = resolve(path);
        writeResponse(response, result);
        return false;
    }

    /**
     * 按请求路径解析最终响应：身份选择页、静态文件、单页回落或业务 404。
     *
     * @param requestPath 不含查询串的请求路径
     * @return 200 页面/文件响应或 404 业务错误响应
     */
    public ResponseEntity<byte[]> resolve(String requestPath) {
        String path = normalizeRequestPath(requestPath);
        if (path.equals("/api") || path.startsWith("/api/")) {
            return notFound();
        }
        // ---- 段落：单实例固定三端合并，根页选择身份并按路径分区托管 ----
        if (path.equals("/") || path.equals("/choose")) {
            return htmlResponse(renderChoosePage(true));
        }
        if (isPartition(path, "/teacher")) {
            return staticOrSpa(staticRoot(config.server().teacherStaticDir()), stripPrefix(path, "/teacher"));
        }
        if (isPartition(path, "/student")) {
            return staticOrSpa(staticRoot(config.server().studentStaticDir()), stripPrefix(path, "/student"));
        }
        if (isPartition(path, "/admin")) {
            return staticOrSpa(staticRoot(config.server().staticDir()), stripPrefix(path, "/admin"));
        }
        if (isPartition(path, "/vue-shell") && config.server().vueShellEnabled()) {
            return staticOrSpa(staticRoot(config.server().staticDir()), stripPrefix(path, "/vue-shell"));
        }
        return notFound();
    }

    /**
     * 在指定目录内逐段校验并读取静态文件，拒绝越界路径。
     *
     * @param root 静态目录根（绝对路径）
     * @param rel  相对路径，允许为空（视为 index.html）
     * @return 命中的文件内容与媒体类型；越界或不存在时返回空
     */
    public Optional<StaticFile> safeStaticFile(Path root, String rel) {
        if (root == null || rel == null) {
            return Optional.empty();
        }
        // ---- 段落：逐段过滤危险成分 ----
        if (isUnsafeRelativePath(rel)) {
            return Optional.empty();
        }
        Path normalizedRoot = root.toAbsolutePath().normalize();
        Path target = normalizedRoot;
        for (String part : rel.split("/")) {
            if (part.isEmpty() || ".".equals(part)) {
                continue;
            }
            target = target.resolve(part).normalize();
            if (!target.startsWith(normalizedRoot)) {
                return Optional.empty();
            }
        }
        // ---- 段落：读取常规文件并解析媒体类型 ----
        try {
            if (!Files.isRegularFile(target)) {
                return Optional.empty();
            }
            Path realRoot = normalizedRoot.toRealPath();
            Path realTarget = target.toRealPath();
            if (!realTarget.startsWith(realRoot) || !Files.isRegularFile(realTarget)) {
                return Optional.empty();
            }
            String name = realTarget.getFileName().toString();
            String mime = MediaTypeFactory.getMediaType(name)
                    .map(MediaType::toString)
                    .orElse("application/octet-stream");
            if (mime.startsWith("text/html")) {
                mime = "text/html; charset=utf-8";
            }
            return Optional.of(new StaticFile(Files.readAllBytes(realTarget), mime));
        } catch (IOException | SecurityException ex) {
            LOG.debug("静态文件读取失败：{}", ex.getClass().getSimpleName());
            return Optional.empty();
        }
    }

    /**
     * 安全读取静态文件，找不到时回落到同目录的 index.html；不安全路径直接拒绝回落。
     *
     * @param root 静态目录根（绝对路径）
     * @param rel  相对路径
     * @return 文件响应或业务 404 响应
     */
    public ResponseEntity<byte[]> staticOrSpa(Path root, String rel) {
        if (isUnsafeRelativePath(rel)) {
            return notFound();
        }
        Optional<StaticFile> direct = safeStaticFile(root, rel == null || rel.isEmpty() ? "index.html" : rel);
        if (direct.isPresent()) {
            return fileResponse(direct.get());
        }
        return safeStaticFile(root, "index.html")
                .map(this::fileResponse)
                .orElseGet(this::notFound);
    }

    /**
     * 渲染合并模式身份选择页；所有动态文案均经 HTML 转义。
     *
     * @param includeAdmin 是否展示管理员入口（三端合并模式为 true）
     * @return 完整 HTML 文档
     */
    public String renderChoosePage(boolean includeAdmin) {
        return renderChoosePage(includeAdmin, strings);
    }

    /**
     * 用给定文案表渲染身份选择页，供页面装配与转义测试复用。
     *
     * @param includeAdmin 是否展示管理员入口
     * @param values       文案键值表；缺失键回退默认中文文案
     * @return 完整 HTML 文档
     */
    public static String renderChoosePage(boolean includeAdmin, Map<String, String> values) {
        // ---- 段落：选取标题、品牌与提示文案 ----
        Map<String, String> lookup = values == null ? DEFAULT_STRINGS : values;
        String brand = text(lookup, "portal.brand_name", text(lookup, "project.name", "信息管理系统"));
        String title = includeAdmin
                ? text(lookup, "portal.choose_identity", "请选择登录身份")
                : text(lookup, "portal.choose_title", "请选择系统");
        String hint = includeAdmin
                ? text(lookup, "portal.choose_login_hint", "选择身份后，输入账号和密码登录")
                : "";
        // ---- 段落：构造身份卡片，所有动态值逐一转义 ----
        String cards;
        if (includeAdmin) {
            String admin = HtmlEscape.escape(text(lookup, "portal.role_admin", "管理员"));
            String teacher = HtmlEscape.escape(text(lookup, "portal.role_teacher", "教师"));
            String student = HtmlEscape.escape(text(lookup, "portal.role_student", "学生"));
            String noRegister = HtmlEscape.escape(text(lookup, "portal.admin_no_register", "管理员不支持注册"));
            String enterAdmin = HtmlEscape.escape(text(lookup, "portal.enter_admin", "进入管理员系统"));
            cards = "<a class=\"card admin\" href=\"/admin/\"><span class=\"icon\">管</span>"
                    + "<span class=\"label\">" + admin + "</span><span class=\"sub\">" + noRegister
                    + "</span><span class=\"action\">" + enterAdmin + "</span></a>"
                    + "<a class=\"card teacher\" href=\"/teacher/\"><span class=\"icon\">师</span>"
                    + "<span class=\"label\">" + teacher + "</span><span class=\"action\">" + teacher + "</span></a>"
                    + "<a class=\"card student\" href=\"/student/\"><span class=\"icon\">学</span>"
                    + "<span class=\"label\">" + student + "</span><span class=\"action\">" + student + "</span></a>";
        } else {
            String teacher = HtmlEscape.escape(text(lookup, "portal.enter_teacher", "进入教师系统"));
            String student = HtmlEscape.escape(text(lookup, "portal.enter_student", "进入学生系统"));
            cards = "<a class=\"card teacher\" href=\"/teacher/\"><span class=\"icon\">师</span>"
                    + "<span class=\"label\">" + teacher + "</span></a>"
                    + "<a class=\"card student\" href=\"/student/\"><span class=\"icon\">学</span>"
                    + "<span class=\"label\">" + student + "</span></a>";
        }
        // ---- 段落：输出单页 HTML ----
        String hintHtml = hint.isEmpty() ? "" : "<p class=\"hint\">" + HtmlEscape.escape(hint) + "</p>";
        return "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"UTF-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>" + HtmlEscape.escape(title) + " · " + HtmlEscape.escape(brand) + "</title><style>"
                + "*{box-sizing:border-box}body{margin:0;min-height:100vh;display:flex;align-items:center;"
                + "justify-content:center;background:#f4f6fa;color:#1f2937;font-family:-apple-system,"
                + "BlinkMacSystemFont,\"Segoe UI\",\"PingFang SC\",\"Microsoft YaHei\",sans-serif}"
                + ".wrap{width:min(820px,92vw);text-align:center}"
                + ".brand{font-size:14px;letter-spacing:.08em;color:#64748b}"
                + "h1{margin:14px 0 8px;font-size:28px;font-weight:600}"
                + ".hint{margin:0 0 30px;color:#64748b;font-size:14px}"
                + ".cards{display:grid;grid-template-columns:repeat(auto-fit,minmax(210px,1fr));gap:18px}"
                + "a.card{display:flex;flex-direction:column;align-items:center;justify-content:center;"
                + "min-height:176px;padding:24px;border-radius:14px;background:#fff;color:#1f2937;"
                + "text-decoration:none;border:1px solid #e2e8f0;box-shadow:0 6px 18px rgba(15,23,42,.04);"
                + "transition:transform .15s,border-color .15s,box-shadow .15s}"
                + "a.card:hover{transform:translateY(-3px);border-color:#2563eb;box-shadow:0 12px 28px rgba(37,99,235,.12)}"
                + ".icon{width:44px;height:44px;border-radius:12px;display:grid;place-items:center;"
                + "font-size:20px;font-weight:600;margin-bottom:14px;background:#eff6ff;color:#2563eb}"
                + ".student .icon{background:#ecfdf5;color:#059669}"
                + ".admin .icon{background:#fef3c7;color:#b45309}"
                + ".label{font-size:17px;font-weight:600}"
                + ".sub{font-size:12px;color:#94a3b8;margin-top:6px}"
                + ".action{font-size:13px;color:#2563eb;margin-top:12px}</style></head><body><div class=\"wrap\">"
                + "<div class=\"brand\">" + HtmlEscape.escape(brand) + "</div><h1>"
                + HtmlEscape.escape(title) + "</h1>" + hintHtml + "<div class=\"cards\">" + cards
                + "</div></div></body></html>";
    }

    /**
     * 逐段判断相对路径是否包含越界成分；拒绝上级目录、绝对路径、反斜杠与空字节。
     *
     * @param rel 相对路径
     * @return 不安全返回 true
     */
    public static boolean isUnsafeRelativePath(String rel) {
        if (rel == null || rel.isEmpty()) {
            return false;
        }
        if (rel.indexOf('\0') >= 0 || rel.indexOf('\\') >= 0 || rel.startsWith("/")) {
            return true;
        }
        String lower = rel.toLowerCase(java.util.Locale.ROOT);
        if (lower.contains("%2e") || lower.contains("%00") || lower.contains("%2f")
                || lower.contains("%5c")) {
            return true;
        }
        if (rel.length() >= 2 && Character.isLetter(rel.charAt(0)) && rel.charAt(1) == ':') {
            return true;
        }
        for (String part : rel.split("/", -1)) {
            if ("..".equals(part) || part.indexOf('\0') >= 0) {
                return true;
            }
        }
        return false;
    }

    /**
     * 静态文件读取结果，包含字节内容与媒体类型。
     *
     * @param content     文件内容
     * @param contentType 响应媒体类型
     */
    public record StaticFile(
            /** 文件字节内容。 */
            byte[] content,
            /** 响应媒体类型。 */
            String contentType
    ) {}

    /** 从语言包目录读取扁平化文案，缺失时回退默认中文表。 */
    private static Map<String, String> loadStrings(AppConfig config, Path baseDir) {
        Map<String, String> result = new LinkedHashMap<>(DEFAULT_STRINGS);
        String locale = config.i18n().defaultLocale();
        String fallback = config.i18n().fallback();
        Path dir = resolveDir(baseDir, config.i18n().dir());
        for (String name : new String[]{locale, fallback}) {
            if (name == null || name.isBlank()) {
                continue;
            }
            Path file = dir.resolve(name.replace('-', '_') + ".toml");
            if (Files.isRegularFile(file)) {
                try {
                    Map<String, Object> root = new Toml().read(file.toFile()).to(LinkedHashMap.class);
                    if (root != null) {
                        flatten("", root, result);
                        break;
                    }
                } catch (RuntimeException ex) {
                    LOG.debug("语言包读取失败，已回退默认文案：{}", ex.getClass().getSimpleName());
                }
            }
        }
        return result;
    }

    /** 将嵌套配置表扁平化为点分键名。 */
    @SuppressWarnings("unchecked")
    private static void flatten(String prefix, Map<String, Object> table, Map<String, String> out) {
        for (Map.Entry<String, Object> entry : table.entrySet()) {
            String key = prefix.isEmpty() ? entry.getKey() : prefix + "." + entry.getKey();
            Object value = entry.getValue();
            if (value instanceof Map<?, ?> nested) {
                flatten(key, (Map<String, Object>) nested, out);
            } else if (value instanceof String text) {
                out.put(key, text);
            }
        }
    }

    /** 解析相对基准目录或绝对目录。 */
    private static Path resolveDir(Path baseDir, String dir) {
        Path raw = Path.of(dir == null || dir.isBlank() ? "i18n" : dir);
        return raw.isAbsolute() ? raw.normalize() : baseDir.resolve(raw).normalize();
    }

    /** 解析静态目录配置值。 */
    private Path staticRoot(String dir) {
        Path raw = Path.of(dir == null || dir.isBlank() ? "web/dist" : dir);
        Path resolved = raw.isAbsolute() ? raw.normalize() : baseDir.resolve(raw).normalize();
        return resolved.toAbsolutePath().normalize();
    }

    /** 读取文案键，缺失或空白时返回兜底文案。 */
    private static String text(Map<String, String> values, String key, String fallback) {
        String value = values.get(key);
        return value == null || value.isBlank() ? fallback : value;
    }

    /** 构造默认中文文案表。 */
    private static Map<String, String> defaultStrings() {
        Map<String, String> map = new LinkedHashMap<>();
        map.put("project.name", "信息管理系统");
        map.put("portal.brand_name", "毕业论文全过程管理");
        map.put("portal.choose_title", "请选择系统");
        map.put("portal.choose_identity", "请选择登录身份");
        map.put("portal.choose_login_hint", "选择身份后，输入账号和密码登录");
        map.put("portal.role_admin", "管理员");
        map.put("portal.role_teacher", "教师");
        map.put("portal.role_student", "学生");
        map.put("portal.admin_no_register", "管理员不支持注册");
        map.put("portal.enter_admin", "进入管理员系统");
        map.put("portal.enter_teacher", "进入教师系统");
        map.put("portal.enter_student", "进入学生系统");
        return Map.copyOf(map);
    }

    /** 去掉查询串并规范化路径。 */
    private static String normalizeRequestPath(String requestPath) {
        if (requestPath == null || requestPath.isEmpty()) {
            return "/";
        }
        int query = requestPath.indexOf('?');
        String path = query >= 0 ? requestPath.substring(0, query) : requestPath;
        return path.startsWith("/") ? path : "/" + path;
    }

    /** 取 Servlet 请求中的路径，兼容上下文前缀。 */
    private static String requestPath(HttpServletRequest request) {
        String uri = request.getRequestURI();
        String context = request.getContextPath();
        if (context != null && !context.isEmpty() && uri.startsWith(context)) {
            uri = uri.substring(context.length());
        }
        return normalizeRequestPath(uri);
    }

    /** 判断路径是否落在指定分区下，分区根或带斜杠的子路径均命中。 */
    private static boolean isPartition(String path, String prefix) {
        return path.equals(prefix) || path.startsWith(prefix + "/");
    }

    /** 去掉分区前缀，返回目录内相对路径。 */
    private static String stripPrefix(String path, String prefix) {
        String rest = path.substring(prefix.length());
        return rest.isEmpty() ? "index.html" : rest.substring(1);
    }

    /** 构造业务 404 响应。 */
    private ResponseEntity<byte[]> notFound() {
        return ResponseEntity.status(404)
                .contentType(MediaType.parseMediaType("application/json;charset=UTF-8"))
                .body(NOT_FOUND_JSON.getBytes(StandardCharsets.UTF_8));
    }

    /** 构造带安全响应头的文件响应。 */
    private ResponseEntity<byte[]> fileResponse(StaticFile file) {
        return ResponseEntity.ok()
                .header(NOSNIFF_HEADER, "nosniff")
                .contentType(MediaType.parseMediaType(file.contentType()))
                .body(file.content());
    }

    /** 构造带安全响应头的 HTML 响应。 */
    private ResponseEntity<byte[]> htmlResponse(String html) {
        return ResponseEntity.ok()
                .header(NOSNIFF_HEADER, "nosniff")
                .contentType(MediaType.parseMediaType("text/html; charset=utf-8"))
                .body(html.getBytes(StandardCharsets.UTF_8));
    }

    /** 将解析结果写入原生响应，供拦截器使用。 */
    private static void writeResponse(HttpServletResponse response, ResponseEntity<byte[]> result)
            throws IOException {
        response.setStatus(result.getStatusCode().value());
        MediaType type = result.getHeaders().getContentType();
        if (type != null) {
            response.setContentType(type.toString());
        }
        String nosniff = result.getHeaders().getFirst(NOSNIFF_HEADER);
        if (nosniff != null) {
            response.setHeader(NOSNIFF_HEADER, nosniff);
        }
        if (result.getBody() != null) {
            response.setContentLength(result.getBody().length);
            response.getOutputStream().write(result.getBody());
        }
    }

    /** 写出统一业务 404 响应。 */
    private static void writeNotFound(HttpServletResponse response) throws IOException {
        response.setStatus(404);
        response.setContentType("application/json;charset=UTF-8");
        response.getWriter().write(NOT_FOUND_JSON);
    }
}
