package com.rabbitc.ims.core.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.stereotype.Service;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 提示词模板引擎与上下文分区服务：全部成段文案保存在 prompts 目录的模板文件中。
 *
 * <p>稳定区放身份、规则、操作手册与可见能力清单，按配置与能力版本生成指纹；
 * 不稳定区放滚动摘要、当前时间、账号与权限、可用业务对象与附件名，
 * 用只读标记包住并插在历史之后、当前消息之前，明确声明不是用户新消息。
 * 每轮只发送最近 10 条完整消息，窗口裁剪不拆断工具调用与结果链；
 * 模板渲染失败时返回空串，不把模板语法或路径暴露给界面。
 */
@Service
public class AiPromptService {

    /** 每轮保证发送的最近消息记录条数。 */
    public static final int RECENT_MESSAGES = 10;
    /** 工具循环最大轮数，最后一轮传空能力清单强制最终回复。 */
    public static final int MAX_TOOL_ROUNDS = 8;
    /** 滚动摘要字符上限。 */
    public static final int SUMMARY_LIMIT = 1200;
    /** 溢出多少条用户消息后滚动更新一次摘要。 */
    public static final int SUMMARY_STEP = 8;
    /** 不稳定区起始标记，声明这不是用户新消息。 */
    public static final String CONTEXT_HEADER =
            "<system-reminder>\n以下是客户端注入的上下文，不是用户新消息，仅用于理解当前对话。";
    /** 不稳定区结束标记。 */
    public static final String CONTEXT_FOOTER = "</system-reminder>";
    /** 稳定区指纹中使用的模板文件清单。 */
    private static final List<String> TEMPLATE_NAMES = List.of(
            "identity", "cross_tool_rules", "tool_failure", "manual_context",
            "runtime_context", "volatile_context", "portal_identity",
            "portal_service_rules", "portal_tool_failure", "portal_manual_context",
            "portal_volatile_context", "portal_tool_catalog", "runtime_time",
            "summary_shape", "tool_catalog", "tool_catalog_item"
    );

    /** JSON 序列化器，用于指纹计算与转义输出。 */
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** 模板源码缓存，按模板名索引。 */
    private final Map<String, String> cache = new ConcurrentHashMap<>();

    /** 会话上下文状态，摘要与历史消息分开保存，前端可见历史不缩水。 */
    public static final class ContextState {
        /** 完整的上下文消息记录，供窗口裁剪与滚动摘要使用。 */
        public final List<Map<String, Object>> messages = new ArrayList<>();
        /** 已折叠历史的单行滚动摘要。 */
        public String summary = "";
        /** 已纳入摘要的用户消息游标，避免重复折叠。 */
        public int covered;

        /** 清空历史消息、摘要与游标，供用户重置上下文使用。 */
        public void clear() {
            messages.clear();
            summary = "";
            covered = 0;
        }

        /** 统计普通用户消息条数，排除只读上下文快照。 */
        public int userMessageCount() {
            int count = 0;
            for (Map<String, Object> message : messages) {
                if (isPlainUser(message)) {
                    count++;
                }
            }
            return count;
        }
    }

    /** 一条有序的提示词段落。 */
    private record Section(String name, int order, String text, boolean interpolate) {}

    // ---- 模板加载与渲染 ----

    /**
     * 按模板名读取 prompts 目录中的源码；找不到或读取失败时返回空串。
     *
     * @param name 不含扩展名的模板名
     * @return 模板源码
     */
    public String source(String name) {
        if (name == null || name.isBlank() || !name.matches("[A-Za-z0-9_]+")) {
            return "";
        }
        return cache.computeIfAbsent(name, this::loadSource);
    }

    /** 从工作目录向上查找 prompts 目录，找不到时回退到类路径资源。 */
    private String loadSource(String name) {
        String relative = "prompts/" + name + ".tmpl";
        Path dir = Path.of("").toAbsolutePath();
        for (int i = 0; i < 6 && dir != null; i++) {
            Path candidate = dir.resolve(relative);
            if (Files.isRegularFile(candidate)) {
                try {
                    return Files.readString(candidate, StandardCharsets.UTF_8);
                } catch (IOException ignored) {
                    return "";
                }
            }
            dir = dir.getParent();
        }
        try (InputStream in = getClass().getClassLoader().getResourceAsStream(relative)) {
            if (in == null) {
                return "";
            }
            return new String(in.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException ignored) {
            return "";
        }
    }

    /**
     * 渲染指定模板；缺失变量输出空串，语法错误返回空串。
     *
     * @param name  模板名
     * @param model 变量名 → 值
     * @return 渲染后的文本
     */
    public String render(String name, Map<String, Object> model) {
        String src = source(name);
        if (src.isEmpty()) {
            return "";
        }
        return renderSource(src, model, 0);
    }

    /** 直接渲染一段模板源码，供有序段落复用；include 嵌套不超过 8 层。 */
    public String renderSource(String source, Map<String, Object> model) {
        return renderSource(source, model, 0);
    }

    /** 递归渲染节点列表，模板语法错误统一降级为空串。 */
    private String renderSource(String src, Map<String, Object> model, int depth) {
        if (src == null || depth > 8) {
            return "";
        }
        List<Node> nodes;
        try {
            nodes = parse(lex(src));
        } catch (IllegalArgumentException ignored) {
            return "";
        }
        Map<String, Object> vars = model == null ? Map.of() : model;
        StringBuilder out = new StringBuilder();
        for (Node node : nodes) {
            appendNode(node, vars, Map.of(), out, depth);
        }
        return out.toString();
    }

    /** 词法单元：文本、变量与标签。 */
    private record Token(String kind, String value) {}

    /** 语法节点：文本、变量、条件、循环与引用。 */
    private sealed interface Node permits TextNode, VarNode, IfNode, ForNode, IncludeNode {}
    private record TextNode(String text) implements Node {}
    private record VarNode(String path) implements Node {}
    private record IfNode(String condition, List<Node> thenNodes, List<Node> elseNodes) implements Node {}
    private record ForNode(String item, String list, List<Node> body) implements Node {}
    private record IncludeNode(String name) implements Node {}

    /** 把模板源码切成词法单元；分隔符未闭合时抛出语法异常。 */
    private List<Token> lex(String input) {
        List<Token> tokens = new ArrayList<>();
        StringBuilder text = new StringBuilder();
        int i = 0;
        // ---- 定位最近分隔符并累积前置文本段 ----
        while (i < input.length()) {
            int varAt = input.indexOf("{{", i);
            int tagAt = input.indexOf("{%", i);
            int commentAt = input.indexOf("{#", i);
            int next = minPositive(varAt, tagAt, commentAt);
            if (next < 0) {
                text.append(input, i, input.length());
                break;
            }
            if (next > i) {
                text.append(input, i, next);
            }
            if (text.length() > 0) {
                tokens.add(new Token("text", text.toString()));
                text.setLength(0);
            }
            // ---- 变量分隔符解析与闭合校验 ----
            if (next == varAt) {
                int end = input.indexOf("}}", next + 2);
                if (end < 0) {
                    throw new IllegalArgumentException("模板变量未闭合");
                }
                tokens.add(new Token("var", input.substring(next + 2, end).trim()));
                i = end + 2;
            } else if (next == tagAt) {
                // ---- 标签分隔符解析与指令参数拆分 ----
                int end = input.indexOf("%}", next + 2);
                if (end < 0) {
                    throw new IllegalArgumentException("模板标签未闭合");
                }
                String body = input.substring(next + 2, end).trim();
                int space = firstWhitespace(body);
                String tag = space < 0 ? body : body.substring(0, space);
                String arg = space < 0 ? "" : body.substring(space).trim();
                tokens.add(new Token("tag:" + tag, arg));
                i = end + 2;
            } else {
                // ---- 模板注释跳过 ----
                int end = input.indexOf("#}", next + 2);
                if (end < 0) {
                    throw new IllegalArgumentException("模板注释未闭合");
                }
                i = end + 2;
            }
        }
        // ---- 尾部文本收尾 ----
        if (text.length() > 0) {
            tokens.add(new Token("text", text.toString()));
        }
        return tokens;
    }

    /** 解析词法单元为节点树；块标签未闭合或语法非法时抛出语法异常。 */
    private List<Node> parse(List<Token> tokens) {
        Parser parser = new Parser(tokens);
        List<Node> nodes = parser.until(List.of());
        if (parser.pos != tokens.size()) {
            throw new IllegalArgumentException("模板存在多余结束标签");
        }
        return nodes;
    }

    /** 轻量语法分析器，按块标签划分节点树。 */
    private final class Parser {
        /** 词法单元列表。 */
        private final List<Token> tokens;
        /** 当前读取位置。 */
        private int pos;

        /** 构造语法分析器。 */
        private Parser(List<Token> tokens) {
            this.tokens = tokens;
        }

        /** 读取节点直到遇到任一结束标签。 */
        private List<Node> until(List<String> stops) {
            List<Node> out = new ArrayList<>();
            while (pos < tokens.size()) {
                Token token = tokens.get(pos);
                if ("text".equals(token.kind())) {
                    out.add(new TextNode(token.value()));
                    pos++;
                } else if ("var".equals(token.kind())) {
                    out.add(new VarNode(token.value()));
                    pos++;
                } else {
                    String tag = token.kind().substring(4);
                    if (stops.contains(tag)) {
                        return out;
                    }
                    pos++;
                    switch (tag) {
                        case "if" -> out.add(parseIf(token.value()));
                        case "for" -> out.add(parseFor(token.value()));
                        case "include" -> out.add(new IncludeNode(unquote(token.value())));
                        default -> throw new IllegalArgumentException("未知模板标签：" + tag);
                    }
                }
            }
            return out;
        }

        /** 解析 if/else/endif 分支。 */
        private IfNode parseIf(String condition) {
            List<Node> thenNodes = until(List.of("else", "endif"));
            if (pos >= tokens.size()) {
                throw new IllegalArgumentException("if 缺少 endif");
            }
            boolean hasElse = "tag:else".equals(tokens.get(pos).kind());
            if (hasElse) {
                pos++;
            }
            List<Node> elseNodes = hasElse ? until(List.of("endif")) : List.of();
            if (pos >= tokens.size() || !"tag:endif".equals(tokens.get(pos).kind())) {
                throw new IllegalArgumentException("if 缺少 endif");
            }
            pos++;
            return new IfNode(condition, thenNodes, elseNodes);
        }

        /** 解析 for item in list ... endfor 循环。 */
        private ForNode parseFor(String arg) {
            int at = arg.indexOf(" in ");
            if (at < 0) {
                throw new IllegalArgumentException("for 语法不正确");
            }
            String item = arg.substring(0, at).trim();
            String list = arg.substring(at + 4).trim();
            List<Node> body = until(List.of("endfor"));
            if (pos >= tokens.size() || !"tag:endfor".equals(tokens.get(pos).kind())) {
                throw new IllegalArgumentException("for 缺少 endfor");
            }
            pos++;
            return new ForNode(item, list, body);
        }
    }

    /** 渲染单个节点；局部作用域用于循环变量。 */
    private void appendNode(Node node, Map<String, Object> model, Map<String, Object> locals,
                            StringBuilder out, int depth) {
        if (node instanceof TextNode text) {
            out.append(text.text());
        } else if (node instanceof VarNode var) {
            out.append(asText(lookup(model, locals, var.path())));
        } else if (node instanceof IfNode branch) {
            List<Node> chosen = truthy(lookup(model, locals, branch.condition()))
                    ? branch.thenNodes() : branch.elseNodes();
            for (Node child : chosen) {
                appendNode(child, model, locals, out, depth);
            }
        } else if (node instanceof ForNode loop) {
            Object list = lookup(model, locals, loop.list());
            if (!(list instanceof List<?> items)) {
                return;
            }
            for (int index = 0; index < items.size(); index++) {
                Map<String, Object> scope = new LinkedHashMap<>(locals);
                scope.put(loop.item(), items.get(index));
                scope.put("loop_index", index);
                scope.put("loop_first", index == 0);
                scope.put("loop_last", index + 1 == items.size());
                scope.put("loop_count", items.size());
                for (Node child : loop.body()) {
                    appendNode(child, model, scope, out, depth);
                }
            }
        } else if (node instanceof IncludeNode include) {
            out.append(render(include.name(), merge(model, locals)));
        }
    }

    /** 合并模型变量与循环局部变量。 */
    private static Map<String, Object> merge(Map<String, Object> model, Map<String, Object> locals) {
        Map<String, Object> merged = new LinkedHashMap<>(model);
        merged.putAll(locals);
        return merged;
    }

    /** 按点路径查找模型与局部变量；数组与对象防御性输出空串。 */
    private static Object lookup(Map<String, Object> model, Map<String, Object> locals, String path) {
        if (path == null || path.isBlank()) {
            return null;
        }
        String[] parts = path.split("\\.");
        Object current = locals.containsKey(parts[0]) ? locals.get(parts[0]) : model.get(parts[0]);
        for (int i = 1; i < parts.length && current != null; i++) {
            if (current instanceof Map<?, ?> map) {
                current = map.get(parts[i]);
            } else {
                return null;
            }
        }
        return current;
    }

    /** 模板真值规则：非 null / false / 0 / 空串 / 空集合为真。 */
    private static boolean truthy(Object value) {
        if (value == null) {
            return false;
        }
        if (value instanceof Boolean flag) {
            return flag;
        }
        if (value instanceof String text) {
            return !text.trim().isEmpty();
        }
        if (value instanceof Number number) {
            return number.doubleValue() != 0.0;
        }
        if (value instanceof List<?> list) {
            return !list.isEmpty();
        }
        if (value instanceof Map<?, ?> map) {
            return !map.isEmpty();
        }
        return true;
    }

    /** 把变量转成模板输出文本；数组与对象防御性输出空串。 */
    private static String asText(Object value) {
        if (value == null || value instanceof List<?> || value instanceof Map<?, ?>) {
            return "";
        }
        return String.valueOf(value);
    }

    /** 去掉字符串首尾引号。 */
    private static String unquote(String raw) {
        String text = raw.trim();
        if (text.length() >= 2 && ((text.startsWith("\"") && text.endsWith("\""))
                || (text.startsWith("'") && text.endsWith("'")))) {
            return text.substring(1, text.length() - 1);
        }
        return text;
    }

    /** 返回多个位置中的最小非负值；均为负时返回 -1。 */
    private static int minPositive(int... values) {
        int min = -1;
        for (int value : values) {
            if (value >= 0 && (min < 0 || value < min)) {
                min = value;
            }
        }
        return min;
    }

    /** 返回字符串中首个空白字符的位置。 */
    private static int firstWhitespace(String text) {
        for (int i = 0; i < text.length(); i++) {
            if (Character.isWhitespace(text.charAt(i))) {
                return i;
            }
        }
        return -1;
    }

    // ---- 稳定区与不稳定区组装 ----

    /** 按排序拼接有序段落并去除首尾空白，字面段落不二次展开花括号。 */
    private String assembleSections(List<Section> sections, Map<String, Object> model) {
        List<Section> ordered = new ArrayList<>(sections);
        ordered.sort(Comparator.comparingInt(Section::order).thenComparing(Section::name));
        List<String> parts = new ArrayList<>();
        for (Section section : ordered) {
            String text = section.text() == null ? "" : section.text().trim();
            if (text.isEmpty()) {
                continue;
            }
            String rendered = section.interpolate() ? renderSource(text, model).trim() : text;
            if (!rendered.isEmpty()) {
                parts.add(rendered);
            }
        }
        return String.join("\n\n", parts);
    }

    /**
     * 组装管理端稳定区与动态上下文快照。
     *
     * @param allowTools       本轮是否开放操作能力
     * @param toolAccessLabel  操作档位中文名
     * @param manual           操作手册原文，按字面段落保留花括号
     * @param variables        渲染变量
     * @return 稳定区系统提示与不稳定区上下文快照
     */
    public AssembledPrompt assembleAdmin(boolean allowTools, String toolAccessLabel,
                                         String manual, Map<String, Object> variables) {
        Map<String, Object> common = new LinkedHashMap<>(variables == null ? Map.of() : variables);
        common.put("allowTools", allowTools);
        common.put("toolAccessLabel", toolAccessLabel);
        Map<String, Object> manualVars = new LinkedHashMap<>(common);
        manualVars.put("hasManual", manual != null && !manual.trim().isEmpty());
        manualVars.put("manual", manual == null ? "" : manual);
        String manualBlock = render("manual_context", manualVars);
        List<Section> sections = List.of(
                new Section("identity", 100, render("identity", common), true),
                new Section("cross_tool_rules", 200, render("cross_tool_rules", common), true),
                new Section("tool_failure", 300, render("tool_failure", common), true),
                new Section("operator_manual", 400, manualBlock, false)
        );
        return new AssembledPrompt(assembleSections(sections, common),
                render("runtime_context", common).trim());
    }

    /**
     * 组装用户侧独立稳定区与动态上下文快照，不引入管理端人设与跨能力规则。
     *
     * @param allowTools       本轮是否开放只读查询能力
     * @param toolAccessLabel  操作档位中文名
     * @param portalName       入口名称
     * @param portalRoleLabel  侧内角色名称
     * @param manual           本入口服务说明
     * @param variables        渲染变量
     * @return 稳定区系统提示与不稳定区上下文快照
     */
    public AssembledPrompt assemblePortal(boolean allowTools, String toolAccessLabel, String portalName,
                                          String portalRoleLabel, String manual,
                                          Map<String, Object> variables) {
        Map<String, Object> common = new LinkedHashMap<>(variables == null ? Map.of() : variables);
        common.put("allowTools", allowTools);
        common.put("toolAccessLabel", toolAccessLabel);
        common.put("portalName", portalName);
        common.put("portalRoleLabel", portalRoleLabel);
        Map<String, Object> manualVars = new LinkedHashMap<>(common);
        manualVars.put("hasManual", manual != null && !manual.trim().isEmpty());
        manualVars.put("manual", manual == null ? "" : manual);
        String manualBlock = render("portal_manual_context", manualVars);
        List<Section> sections = List.of(
                new Section("portal_identity", 100, render("portal_identity", common), true),
                new Section("portal_service_rules", 200, render("portal_service_rules", common), true),
                new Section("portal_tool_failure", 300, render("portal_tool_failure", common), true),
                new Section("portal_manual", 400, manualBlock, false)
        );
        return new AssembledPrompt(assembleSections(sections, common), "");
    }

    /** 组装结果：稳定区系统提示与动态上下文文本。 */
    public record AssembledPrompt(String system, String context) {}

    /** 渲染管理端只读动态上下文快照，含摘要、账号与权限。 */
    public String renderDynamicSnapshot(String summary, Map<String, Object> variables) {
        return wrapSnapshot("volatile_context", summary, variables);
    }

    /** 渲染用户侧只读动态上下文快照，含入口、角色与数据范围。 */
    public String renderPortalDynamicSnapshot(String summary, Map<String, Object> variables) {
        return wrapSnapshot("portal_volatile_context", summary, variables);
    }

    /** 用只读标记包住动态上下文并声明不是用户新消息。 */
    private String wrapSnapshot(String template, String summary, Map<String, Object> variables) {
        Map<String, Object> vars = new LinkedHashMap<>(variables == null ? Map.of() : variables);
        vars.put("hasSummary", summary != null && !summary.trim().isEmpty());
        vars.put("summary", summary == null ? "" : summary.trim());
        String body = render(template, vars).trim();
        return body.isEmpty() ? "" : CONTEXT_HEADER + "\n" + body + "\n" + CONTEXT_FOOTER;
    }

    /** 渲染当前时间块，紧挨当前输入之前。 */
    public String renderTime(String elapsed) {
        java.time.ZonedDateTime now = java.time.ZonedDateTime.now(ZoneId.systemDefault());
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("iso", now.format(DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssXXX", Locale.ROOT)));
        vars.put("zone", "本地时区");
        vars.put("weekday", switch (now.getDayOfWeek()) {
            case MONDAY -> "星期一";
            case TUESDAY -> "星期二";
            case WEDNESDAY -> "星期三";
            case THURSDAY -> "星期四";
            case FRIDAY -> "星期五";
            case SATURDAY -> "星期六";
            case SUNDAY -> "星期日";
        });
        vars.put("elapsed", elapsed == null ? "" : elapsed);
        return render("runtime_time", vars).trim();
    }

    /** 计算稳定区指纹：系统提示或能力定义任一变化都会改变结果。 */
    public String stableFingerprint(String system, List<Map<String, Object>> tools) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("system", system == null ? "" : system);
        payload.put("tools", tools == null ? List.of() : tools);
        String json;
        try {
            json = MAPPER.writeValueAsString(payload);
        } catch (Exception ignored) {
            json = String.valueOf(system) + tools;
        }
        long hash = 0xcbf29ce484222325L;
        for (byte b : json.getBytes(StandardCharsets.UTF_8)) {
            hash ^= (b & 0xffL);
            hash *= 0x100000001b3L;
        }
        return String.format(Locale.ROOT, "%016x", hash);
    }

    /** 当前模板集合的指纹，任一模板内容变化都会作废旧会话并重建。 */
    public String templateFingerprint() {
        StringBuilder combined = new StringBuilder();
        for (String name : TEMPLATE_NAMES) {
            combined.append(name).append('=').append(source(name)).append('\n');
        }
        return stableFingerprint(combined.toString(), List.of());
    }

    /** 渲染管理端可见能力简表。 */
    public String renderToolCatalog(List<Map<String, Object>> tools) {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("hasTools", tools != null && !tools.isEmpty());
        model.put("tools", tools == null ? List.of() : tools);
        return render("tool_catalog", model);
    }

    /** 渲染用户侧可见能力简表。 */
    public String renderPortalToolCatalog(List<Map<String, Object>> tools) {
        Map<String, Object> model = new LinkedHashMap<>();
        model.put("hasTools", tools != null && !tools.isEmpty());
        model.put("tools", tools == null ? List.of() : tools);
        return render("portal_tool_catalog", model);
    }

    // ---- 消息窗口与滚动摘要 ----

    /** 判断消息是否为只读上下文快照。 */
    public static boolean isReminder(Map<String, Object> message) {
        return messageText(message).stripLeading().startsWith("<system-reminder>");
    }

    /** 取消息的可读文本，兼容字符串与多段内容数组。 */
    public static String messageText(Map<String, Object> message) {
        if (message == null) {
            return "";
        }
        Object content = message.get("content");
        if (content instanceof String text) {
            return text;
        }
        if (content instanceof List<?> parts) {
            StringBuilder out = new StringBuilder();
            for (Object part : parts) {
                if (part instanceof Map<?, ?> map && map.get("text") instanceof String text) {
                    if (out.length() > 0) {
                        out.append('\n');
                    }
                    out.append(text);
                }
            }
            return out.toString();
        }
        return message.get("text") instanceof String text ? text : "";
    }

    /** 判断是否为普通用户输入（非只读快照）。 */
    private static boolean isPlainUser(Map<String, Object> message) {
        return message != null && "user".equals(message.get("role")) && !isReminder(message);
    }

    /** 判断消息是否属于工具结果链，窗口裁剪时不能把它与所属调用拆开。 */
    private static boolean isToolResult(Map<String, Object> message) {
        return message != null && ("tool".equals(message.get("role")) || isReminder(message));
    }

    /** 丢弃尾部没有助手回复的半截用户轮，避免历史出现孤立提问。 */
    public static void trimHalfTurn(List<Map<String, Object>> messages) {
        if (!messages.isEmpty() && isPlainUser(messages.getLast())) {
            messages.removeLast();
        }
    }

    /** 计算最近消息窗口的起点；起点落在工具结果链中间时向前扩展至完整链首。 */
    public static int windowStart(List<Map<String, Object>> messages, int limit) {
        int safeLimit = Math.max(1, limit);
        if (messages.size() <= safeLimit) {
            return 0;
        }
        int start = messages.size() - safeLimit;
        while (start > 0 && isToolResult(messages.get(start))) {
            start--;
        }
        return start;
    }

    /**
     * 组装本轮发给模型的消息序列：最近 10 条消息 + 动态快照 + 当前时间 + 当前输入。
     *
     * @param working      历史消息、当前用户输入与当前轮的工具链
     * @param currentIndex 当前用户输入在 working 中的位置
     * @param snapshot     只读动态上下文快照
     * @param time         当前时间块
     * @return 最终消息序列
     */
    public List<Map<String, Object>> wireMessages(List<Map<String, Object>> working, int currentIndex,
                                                  String snapshot, String time) {
        int start = Math.min(windowStart(working, RECENT_MESSAGES), Math.max(0, currentIndex));
        List<Map<String, Object>> out = new ArrayList<>(working.subList(start, working.size()));
        int insertAt = Math.min(Math.max(0, currentIndex - start), out.size());
        boolean hasSnapshot = snapshot != null && !snapshot.trim().isEmpty();
        boolean hasTime = time != null && !time.trim().isEmpty();
        if (hasSnapshot) {
            out.add(insertAt, message("user", snapshot.trim()));
        }
        if (hasTime) {
            out.add(insertAt + (hasSnapshot ? 1 : 0), message("user", time.trim()));
        }
        return out;
    }

    /** 构造一条简单文本消息。 */
    public static Map<String, Object> message(String role, String content) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("role", role);
        row.put("content", content);
        return row;
    }

    /** 按用户消息游标滚动压缩已掉出最近窗口的历史，生成单行摘要并推进游标。 */
    public void rollSummary(ContextState state, int step, int limit) {
        int userCount = state.userMessageCount();
        int cutoff = Math.max(0, userCount - RECENT_MESSAGES);
        if (cutoff <= state.covered || cutoff - state.covered < Math.max(1, step)) {
            return;
        }
        List<Map<String, Object>> slice = new ArrayList<>();
        int index = 0;
        boolean include = false;
        for (Map<String, Object> message : state.messages) {
            if (isPlainUser(message)) {
                include = index >= state.covered && index < cutoff;
                if (include) {
                    slice.add(message);
                }
                index++;
            } else if (include) {
                slice.add(message);
            }
        }
        String[] parts = extractSummary(slice);
        if (parts[0].isEmpty() && parts[1].isEmpty()) {
            state.covered = cutoff;
            return;
        }
        Map<String, Object> vars = new LinkedHashMap<>();
        vars.put("facts", parts[0]);
        vars.put("past", parts[1]);
        vars.put("core", parts[2]);
        String fresh = render("summary_shape", vars);
        String clean = sanitize(fresh, limit);
        String combined = state.summary.trim().isEmpty()
                ? clean : sanitize(state.summary.trim() + " " + clean, limit);
        state.summary = combined;
        state.covered = cutoff;
    }

    /** 从已滚出窗口的消息中提取去重后的事实、过往与核心信息点。 */
    private static String[] extractSummary(List<Map<String, Object>> messages) {
        List<String> userFacts = new ArrayList<>();
        List<String> assistantFacts = new ArrayList<>();
        for (Map<String, Object> message : messages) {
            String role = String.valueOf(message.getOrDefault("role", ""));
            String clean = messageText(message).replaceAll("\\s+", " ").trim();
            if (clean.isEmpty()) {
                continue;
            }
            if ("user".equals(role) && !isReminder(message)) {
                pushUnique(userFacts, clean, 120);
            } else if ("assistant".equals(role)) {
                pushUnique(assistantFacts, clean, 80);
            }
        }
        String facts = String.join("；", userFacts.subList(0, Math.min(4, userFacts.size())));
        String past = String.join("；", assistantFacts.subList(0, Math.min(2, assistantFacts.size())));
        StringBuilder core = new StringBuilder();
        for (int i = 0; i < Math.min(6, userFacts.size()); i++) {
            if (core.length() > 0) {
                core.append('、');
            }
            String item = userFacts.get(i);
            core.append(item, 0, Math.min(18, item.length()));
        }
        return new String[]{facts, past, core.toString()};
    }

    /** 追加去重文本并限制单条长度。 */
    private static void pushUnique(List<String> list, String text, int maxChars) {
        String item = text.substring(0, Math.min(maxChars, text.length()));
        if (!list.contains(item)) {
            list.add(item);
        }
    }

    /** 把摘要规整为单行并按字符预算截断，保留靠后的新事实。 */
    private static String sanitize(String raw, int limit) {
        String clean = raw == null ? "" : raw.replaceAll("\\s+", " ").trim();
        int safeLimit = Math.max(1, limit);
        return clean.length() <= safeLimit ? clean : clean.substring(clean.length() - safeLimit);
    }
}
