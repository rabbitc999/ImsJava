package com.rabbitc.ims.core.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.FieldType;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.ModelPermission;
import com.rabbitc.ims.common.meta.OperatorType;
import com.rabbitc.ims.common.meta.RustType;
import com.rabbitc.ims.common.meta.Validator;
import com.rabbitc.ims.db.query.Query;
import com.rabbitc.ims.security.PermissionSnapshot;
import org.springframework.stereotype.Service;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 机器人通道与外部客户端入口：与页面智能助手共用同一业务身份与权限校验。
 *
 * <p>所有兼容协议入口仅取最后一条用户消息作为当前轮输入，忽略调用方传入的系统提示与历史回复，
 * 避免外部客户端覆盖本地业务指令或身份；渠道入站按消息签名与用户绑定校验，
 * 不额外开一套权限体系。出站回复先落库再投递，投递失败保留待补投状态。
 */
@Service
public class BotService {

    /** 流式结束标记，与兼容客户端约定保持一致。 */
    public static final String SSE_DONE = "data: [DONE]";
    /** 出站消息状态：待投递。 */
    private static final String STATUS_PENDING = "PENDING";
    /** 出站消息状态：已投递。 */
    private static final String STATUS_SENT = "SENT";
    /** 出站消息状态：投递失败。 */
    private static final String STATUS_FAILED = "FAILED";
    /** 时间格式。 */
    private static final DateTimeFormatter STAMP =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 可能暴露底层实现的技术名词，命中时统一替换为业务提示。 */
    private static final List<String> TECH_WORDS = List.of(
            "rust", "postgresql", "postgres", "axum", "sqlx", "spring", "jvm", "h2",
            "mysql", "mcp", "json-rpc", "sse", "token", "sql", "panic", "stack"
    );
    /** JSON 读写器。 */
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** 出站消息元数据，仅用于通道内部持久化，不向通用数据接口开放。 */
    private static final ModelMeta OUTBOX_META = outboxMeta();

    /** 管理端认证服务，用于按用户标识重建权限快照。 */
    private final AuthService auth;
    /** 数据库执行器，用于出站消息的持久化与补投。 */
    private final DbExecutor db;
    /** 管理端智能助手服务，与页面共用权限与工具门禁。 */
    private final AiService aiService;
    /** 渠道会话串行锁表，键为「渠道 + 会话」。 */
    private final Map<String, Object> queues = new ConcurrentHashMap<>();
    /** 出站补投串行锁，避免后台任务与手工补投重复投递。 */
    private final Object flushLock = new Object();
    /** 灰度比对累计统计。 */
    private final AtomicLong diffTotal = new AtomicLong();
    /** 灰度比对一致次数。 */
    private final AtomicLong diffSame = new AtomicLong();
    /** 灰度比对差异次数。 */
    private final AtomicLong diffCount = new AtomicLong();

    /**
     * 构造机器人通道服务。
     *
     * @param auth 管理端认证服务
     * @param db 数据库执行器
     * @param aiService 管理端智能助手服务
     */
    public BotService(AuthService auth, DbExecutor db, AiService aiService) {
        this.auth = auth;
        this.db = db;
        this.aiService = aiService;
    }

    // ---- 出站队列元数据 ----

    /** 构造出站消息队列元数据；出站表结构以编译期声明为唯一来源。 */
    private static ModelMeta outboxMeta() {
        int perm = ModelPermission.FORBIDDEN;
        List<FieldDef> fields = List.of(
                field("id", "id", "ID", FieldType.MODEL_ID, RustType.STR, 1),
                field("channel", "channel", "渠道", FieldType.STRING, RustType.STR, 2),
                field("target", "target", "投递地址", FieldType.STRING, RustType.STR, 3),
                field("payload", "payload", "消息内容", FieldType.STRING, RustType.STR, 4),
                field("attempts", "attempts", "投递次数", FieldType.NUMBER, RustType.INT, 5),
                field("nextRetryAt", "next_retry_at", "下次补投时间", FieldType.STRING, RustType.STR, 6),
                field("status", "status", "投递状态", FieldType.STRING, RustType.STR, 7),
                field("error", "error", "失败原因", FieldType.STRING, RustType.STR, 8),
                field("createdAt", "created_at", "创建时间", FieldType.STRING, RustType.STR, 9)
        );
        return new ModelMeta("botOutbox", "出站消息", "bot_outbox", "", "",
                perm, perm, perm, "", "", "", fields);
    }

    /** 构造出站表字段定义。 */
    private static FieldDef field(String name, String column, String text, FieldType type,
                                  RustType rust, int order) {
        return new FieldDef(name, column, text, type, order,
                "id".equals(name), true, ModelPermission.FORBIDDEN, ModelPermission.FORBIDDEN,
                rust, null, null, null, false, Validator.NONE);
    }

    /** 构造与当前方言一致的出站表查询。 */
    private Query outboxQuery() {
        return Query.withDialect(OUTBOX_META, db.dialect());
    }

    // ---- OpenAI 兼容入口 ----

    /**
     * 非流式兼容对话：仅取最后一条用户消息，以当前登录身份调用智能助手。
     *
     * @param user 当前登录用户快照
     * @param body 兼容协议请求体
     * @param ip 来源地址，仅用于审计
     * @return OpenAI 形态的回复对象或业务提示错误体
     */
    public Map<String, Object> completions(PermissionSnapshot user, Map<String, Object> body, String ip) {
        requireUse(user);
        ParsedChat parsed = parseOpenAiBody(body);
        String id = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "");
        long created = System.currentTimeMillis() / 1000L;
        try {
            AiService.ChatResponse response = aiService.chat(user, parsed.chatRequest(), parsed.ip());
            return completionResponse(id, created, parsed.model(), response.reply(), parsed.message());
        } catch (ApiError error) {
            return openaiError(error, "CHAT_FAILED");
        } catch (RuntimeException error) {
            return openaiErrorResponse("CHAT_FAILED", "智能助手暂时无法回复，请稍后重试", "server_error");
        }
    }

    /**
     * 流式兼容对话：返回不带末尾换行的事件行，最后一项为结束标记。
     *
     * @param user 当前登录用户快照
     * @param body 兼容协议请求体
     * @param ip 来源地址，仅用于审计
     * @return 事件行列表
     */
    public List<String> completionsStream(PermissionSnapshot user, Map<String, Object> body, String ip) {
        requireUse(user);
        ParsedChat parsed = parseOpenAiBody(body);
        String id = "chatcmpl-" + UUID.randomUUID().toString().replace("-", "");
        long created = System.currentTimeMillis() / 1000L;
        List<String> events;
        try {
            events = aiService.chatStream(user, parsed.chatRequest(), parsed.ip());
        } catch (ApiError error) {
            return List.of(sseDataLine(openaiError(error, "CHAT_FAILED")), SSE_DONE);
        } catch (RuntimeException error) {
            return List.of(sseDataLine(openaiErrorResponse(
                    "CHAT_FAILED", "智能助手暂时无法回复，请稍后重试", "server_error")), SSE_DONE);
        }
        return ndjsonToSseLines(events, id, created, parsed.model(), parsed.message());
    }

    /**
     * 模型列表：只返回当前用户有权使用的模型。
     *
     * @param user 当前登录用户快照
     * @return 兼容协议模型列表
     */
    public Map<String, Object> models(PermissionSnapshot user) {
        List<Map<String, Object>> data = new ArrayList<>();
        if (user.hasPermission("ai:use")) {
            try {
                Map<String, Object> status = aiService.status(user);
                Object items = status.get("models");
                if (items instanceof List<?> list) {
                    for (Object item : list) {
                        if (item instanceof Map<?, ?> map) {
                            Map<String, Object> row = new LinkedHashMap<>();
                            for (Map.Entry<?, ?> entry : map.entrySet()) {
                                if (entry.getKey() != null) {
                                    row.put(String.valueOf(entry.getKey()), entry.getValue());
                                }
                            }
                            data.add(row);
                        }
                    }
                }
            } catch (RuntimeException ignored) {
                // 模型不可用时不中断列表返回。
            }
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("object", "list");
        out.put("data", data);
        return out;
    }

    // ---- 渠道入站与出站补投 ----

    /**
     * 渠道消息入站：验签、从库重建身份、按会话串行处理，并将回复写入出站队列。
     *
     * @param channel 渠道名称，仅支持 webhook 与 custom
     * @param body 入站消息体
     * @param ip 来源地址，仅用于审计
     * @return 入站处理结果
     */
    public Map<String, Object> inbound(String channel, Map<String, Object> body, String ip) {
        // ---- 渠道名称白名单校验 ----
        String name = channel == null ? "" : channel.trim().toLowerCase(Locale.ROOT);
        if (!"webhook".equals(name) && !"custom".equals(name)) {
            throw ApiError.badRequest("不支持的机器人渠道");
        }
        // ---- 入站验签与用户身份权限重建 ----
        Map<String, Object> safe = body == null ? Map.of() : body;
        verifyInbound(safe);
        String uid = optStr(safe, "userId", "user_id", "uid");
        if (uid == null || uid.isEmpty()) {
            throw ApiError.unauthorized("请提供有效的用户标识");
        }
        PermissionSnapshot user = auth.load(uid);
        if (!user.hasPermission("ai:use")) {
            throw ApiError.forbidden("没有使用智能助手的权限");
        }
        // ---- 会话标识与消息内容提取 ----
        String conversationId = optStr(safe, "conversationId", "conversation_id", "sessionId");
        if (conversationId == null || conversationId.isEmpty()) {
            conversationId = name + ":" + user.uid();
        }
        String message = optStr(safe, "message", "content", "text", "query");
        if (message == null || message.isEmpty()) {
            throw ApiError.badRequest("请填写消息内容");
        }
        // ---- 会话串行锁与智能助手回复生成 ----
        String queueKey = name + ":" + conversationId;
        Object lock = queues.computeIfAbsent(queueKey, k -> new Object());
        String finalConversationId = conversationId;
        String finalMessage = message;
        AiService.ChatResponse reply;
        synchronized (lock) {
            List<String> attachments = parseAttachments(safe);
            attachments.addAll(imageDataUrls(safe));
            AiService.ChatRequest request = new AiService.ChatRequest(
                    finalMessage, optStr(safe, "model"), optStr(safe, "runId", "run_id"),
                    attachments, optBool(safe, true, "allowTools", "allow_tools"),
                    optStr(safe, "toolAccess", "tool_access"),
                    optBool(safe, false, "allowFileWrites", "allow_file_writes"),
                    optBool(safe, false, "deepThinking", "deep_thinking"), null
            );
            String clientIp = optStr(safe, "clientIp", "ip");
            try {
                reply = aiService.chat(user, request, clientIp == null ? "-" : clientIp);
            } catch (ApiError error) {
                throw ApiError.badRequest(businessSafeMessage(error.getMessage()));
            }
        }
        // ---- 出站载荷编码与队列落库 ----
        String target = optStr(safe, "targetUrl", "target_url", "callbackUrl", "callback_url",
                "replyUrl", "reply_url", "target");
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("channel", name);
        payload.put("conversationId", finalConversationId);
        payload.put("userId", user.uid());
        payload.put("message", reply.reply());
        payload.put("reply", reply.reply());
        payload.put("requestId", optStr(safe, "requestId", "request_id"));
        payload.put("createdAt", LocalDateTime.now().format(STAMP));
        String payloadJson;
        try {
            payloadJson = MAPPER.writeValueAsString(payload);
        } catch (Exception error) {
            throw ApiError.internal("回复内容编码失败");
        }
        String outboxId = enqueueOutbox(name, target, payloadJson);
        // ---- 回调投递与入站结果汇总 ----
        String status = deliver(target, payloadJson) ? STATUS_SENT : STATUS_FAILED;
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("ok", true);
        out.put("message", reply.reply());
        out.put("reply", reply.reply());
        out.put("outboxId", outboxId);
        out.put("status", status);
        out.put("conversationId", finalConversationId);
        return out;
    }

    /**
     * 手动触发出站消息队列补投，仅重试待投递与失败消息。
     *
     * @return 成功投递条数
     */
    public int flushOutbox() {
        synchronized (flushLock) {
            int sent = 0;
            Query query = outboxQuery();
            query.whereValue("status", OperatorType.IN,
                    List.of(STATUS_PENDING, STATUS_FAILED));
            query.limit = 100L;
            List<Map<String, Object>> rows;
            try {
                rows = db.selectAll(query);
            } catch (RuntimeException ignored) {
                return 0;
            }
            for (Map<String, Object> raw : rows) {
                Map<String, Object> row = db.toBusinessRow(OUTBOX_META, raw);
                String id = str(row.get("id"));
                String target = str(row.get("target"));
                String payload = str(row.get("payload"));
                int attempts = intOf(row.get("attempts")) + 1;
                if (deliver(target, payload)) {
                    updateOutbox(id, STATUS_SENT, attempts, "");
                    sent++;
                } else {
                    updateOutbox(id, STATUS_FAILED, attempts, "消息暂未能送达");
                }
            }
            return sent;
        }
    }

    /**
     * 读取同库双跑灰度比对统计；只读统计，不触发新的比对。
     *
     * @return 累计总数、一致数与差异数
     */
    public Map<String, Object> diffStats() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("total", diffTotal.get());
        out.put("same", diffSame.get());
        out.put("diff", diffCount.get());
        return out;
    }

    /**
     * 记录一次灰度比对结果，未启用灰度时不产生统计。
     *
     * @param same 新旧实现结果是否一致
     */
    public void recordDiff(boolean same) {
        diffTotal.incrementAndGet();
        if (same) {
            diffSame.incrementAndGet();
        } else {
            diffCount.incrementAndGet();
        }
    }

    /** 写入一条出站消息并返回其编号。 */
    private String enqueueOutbox(String channel, String target, String payload) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("channel", channel);
        row.put("target", target == null ? "" : target);
        row.put("payload", payload);
        row.put("attempts", 0);
        row.put("nextRetryAt", LocalDateTime.now().format(STAMP));
        row.put("status", STATUS_PENDING);
        row.put("error", "");
        row.put("createdAt", LocalDateTime.now().format(STAMP));
        try {
            db.insert(OUTBOX_META, row);
            for (Map<String, Object> raw : db.selectAll(outboxQuery())) {
                Map<String, Object> item = db.toBusinessRow(OUTBOX_META, raw);
                if (payload.equals(str(item.get("payload")))
                        && channel.equals(str(item.get("channel")))) {
                    return str(item.get("id"));
                }
            }
        } catch (RuntimeException ignored) {
            // 出站表不可用时仍返回本轮回复，补投任务稍后重试。
        }
        return "";
    }

    /** 更新出站消息投递状态，不扩散技术异常。 */
    private void updateOutbox(String id, String status, int attempts, String error) {
        if (id == null || id.isEmpty()) {
            return;
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("status", status);
        row.put("attempts", attempts);
        row.put("error", error);
        row.put("nextRetryAt", LocalDateTime.now().plusMinutes(Math.min(attempts, 6) * 5L).format(STAMP));
        try {
            db.update(OUTBOX_META, id, row);
        } catch (RuntimeException ignored) {
            // 状态更新失败不中断补投循环。
        }
    }

    /** 尝试把消息投递到配置的回调地址；未配置或不安全时视为失败。 */
    private boolean deliver(String target, String payload) {
        if (target == null || target.isBlank() || !isSafeTarget(target)) {
            return false;
        }
        try {
            HttpClient client = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
            HttpRequest request = HttpRequest.newBuilder(URI.create(target))
                    .timeout(Duration.ofSeconds(10))
                    .header("Content-Type", "application/json; charset=UTF-8")
                    .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8))
                    .build();
            HttpResponse<String> response = client.send(request, HttpResponse.BodyHandlers.ofString());
            return response.statusCode() >= 200 && response.statusCode() < 300;
        } catch (Exception ignored) {
            return false;
        }
    }

    /** 仅允许投递到明文的本地或内网回呼地址，禁止把消息转发到外部任意地址。 */
    private static boolean isSafeTarget(String raw) {
        try {
            URI uri = URI.create(raw.trim());
            String scheme = uri.getScheme();
            if (!"http".equalsIgnoreCase(scheme) && !"https".equalsIgnoreCase(scheme)) {
                return false;
            }
            String host = uri.getHost();
            if (host == null || host.isBlank()) {
                return false;
            }
            String lower = host.toLowerCase(Locale.ROOT);
            return "localhost".equals(lower) || "127.0.0.1".equals(lower)
                    || lower.startsWith("192.168.") || lower.startsWith("10.")
                    || lower.matches("^172\\.(1[6-9]|2\\d|3[01])\\..*");
        } catch (RuntimeException ignored) {
            return false;
        }
    }

    /** 校验入站签名；未配置密钥时跳过，配置后使用等时比较防止时序侧信道。 */
    private void verifyInbound(Map<String, Object> body) {
        String rawSecret = System.getenv("IMS_BOT_SECRET");
        if (rawSecret == null || rawSecret.isBlank()) {
            return;
        }
        String signature = extractSignature(body);
        String raw = optStr(body, "rawBody");
        if (raw == null) {
            try {
                raw = MAPPER.writeValueAsString(body);
            } catch (Exception ignored) {
                raw = "";
            }
        }
        if (!verifySignature(rawSecret.getBytes(StandardCharsets.UTF_8), raw, signature == null ? "" : signature)) {
            throw ApiError.unauthorized("消息校验未通过");
        }
    }

    /**
     * 使用等时比较校验入站签名，兼容十六进制与 Base64 编码，允许 sha256= 前缀。
     *
     * @param secret 签名密钥字节
     * @param rawBody 原始消息正文
     * @param signature 入站签名
     * @return 验签通过返回 true
     */
    public static boolean verifySignature(byte[] secret, String rawBody, String signature) {
        if (secret == null || secret.length == 0 || rawBody == null || signature == null) {
            return false;
        }
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(secret, "HmacSHA256"));
            byte[] digest = mac.doFinal(rawBody.getBytes(StandardCharsets.UTF_8));
            String candidate = signature.trim();
            if (candidate.regionMatches(true, 0, "sha256=", 0, 7)) {
                candidate = candidate.substring(7).trim();
            }
            byte[] expectedHex = HexFormat.of().formatHex(digest).getBytes(StandardCharsets.US_ASCII);
            if (MessageDigest.isEqual(expectedHex, candidate.getBytes(StandardCharsets.US_ASCII))) {
                return true;
            }
            byte[] decoded = Base64.getDecoder().decode(candidate);
            return MessageDigest.isEqual(digest, decoded);
        } catch (Exception ignored) {
            return false;
        }
    }

    /** 从请求体或其 headers 对象中提取签名头。 */
    private static String extractSignature(Map<String, Object> body) {
        for (String key : List.of("signature", "sign", "xSignature", "x-signature",
                "xBotSignature", "x-bot-signature")) {
            String value = str(body.get(key));
            if (!value.isEmpty()) {
                return value;
            }
        }
        Object headers = body.get("headers");
        if (headers instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String key = entry.getKey() == null ? "" : String.valueOf(entry.getKey()).toLowerCase(Locale.ROOT);
                if (List.of("signature", "x-signature", "x-bot-signature", "x-hub-signature-256").contains(key)) {
                    String value = str(entry.getValue());
                    if (!value.isEmpty()) {
                        return value;
                    }
                }
            }
        }
        return null;
    }

    // ---- 请求映射与响应包装 ----

    /** 解析兼容协议请求体，只取最后一条用户消息作为当前轮输入。 */
    private static ParsedChat parseOpenAiBody(Map<String, Object> body) {
        // ---- 消息列表校验与末条用户消息提取 ----
        Map<String, Object> safe = body == null ? Map.of() : body;
        Object messagesObj = safe.get("messages");
        if (!(messagesObj instanceof List<?> messages) || messages.isEmpty()) {
            throw ApiError.badRequest("请提供对话消息列表");
        }
        Map<String, Object> last = null;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof Map<?, ?> item
                    && "user".equals(str(item.get("role")))) {
                last = new LinkedHashMap<>();
                for (Map.Entry<?, ?> entry : item.entrySet()) {
                    if (entry.getKey() != null) {
                        last.put(String.valueOf(entry.getKey()), entry.getValue());
                    }
                }
                break;
            }
        }
        if (last == null) {
            throw ApiError.badRequest("请提供用户消息");
        }
        // ---- 文本与内嵌图片内容解析 ----
        List<String> texts = new ArrayList<>();
        List<String> images = new ArrayList<>();
        Object content = last.get("content");
        if (content instanceof String string) {
            texts.add(string);
        } else if (content instanceof List<?> parts) {
            for (Object part : parts) {
                if (!(part instanceof Map<?, ?> map)) {
                    continue;
                }
                String type = str(map.get("type"));
                if ("text".equals(type)) {
                    texts.add(str(map.get("text")));
                } else if ("image_url".equals(type)) {
                    Object urlObj = map.get("image_url");
                    String url = urlObj instanceof Map<?, ?> urlMap
                            ? str(urlMap.get("url")) : str(urlObj);
                    String lower = url.toLowerCase(Locale.ROOT);
                    if (lower.startsWith("data:image/") && lower.contains(";base64,")) {
                        images.add(url);
                    } else {
                        throw ApiError.badRequest("图片仅支持直接上传的内容，不支持远程地址");
                    }
                }
            }
        }
        String text = String.join("\n", texts).trim();
        if (text.isEmpty() && images.isEmpty()) {
            throw ApiError.badRequest("请填写对话内容");
        }
        // ---- 附件合并与归一化对话请求构造 ----
        List<String> attachments = parseAttachments(safe);
        attachments.addAll(images);
        String clientIp = optStr(safe, "clientIp", "ip");
        return new ParsedChat(
                text.isEmpty() ? "[图片]" : text,
                optStr(safe, "model"),
                "default",
                optStr(safe, "runId", "run_id"),
                attachments,
                optBool(safe, true, "allowTools", "allow_tools"),
                optStr(safe, "toolAccess", "tool_access"),
                optBool(safe, false, "allowFileWrites", "allow_file_writes"),
                optBool(safe, false, "deepThinking", "deep_thinking"),
                optStr(safe, "conversationId", "conversation_id"),
                clientIp == null || clientIp.isEmpty() ? "-" : clientIp
        );
    }

    /** 解析附件标识列表，兼容字符串与含 id 或 fileId 的对象。 */
    private static List<String> parseAttachments(Map<String, Object> body) {
        List<String> out = new ArrayList<>();
        Object items = body.get("attachments");
        if (!(items instanceof List<?> list)) {
            return out;
        }
        for (Object item : list) {
            if (item instanceof String string) {
                String trimmed = string.trim();
                if (!trimmed.isEmpty()) {
                    out.add(trimmed);
                }
            } else if (item instanceof Map<?, ?> map) {
                String id = str(map.get("id"));
                if (id.isEmpty()) {
                    id = str(map.get("fileId"));
                }
                if (!id.isEmpty()) {
                    out.add(id);
                }
            }
        }
        return out;
    }

    /** 提取消息中允许的内嵌图片内容，忽略远程地址。 */
    private static List<String> imageDataUrls(Map<String, Object> body) {
        List<String> out = new ArrayList<>();
        Object items = body.get("images");
        if (!(items instanceof List<?> list)) {
            return out;
        }
        for (Object item : list) {
            String url = str(item);
            String lower = url.toLowerCase(Locale.ROOT);
            if (lower.startsWith("data:image/") && lower.contains(";base64,")) {
                out.add(url);
            }
        }
        return out;
    }

    /** 构造非流式回复对象。 */
    private static Map<String, Object> completionResponse(String id, long created, String model,
                                                          String content, String prompt) {
        int promptTokens = estimateTokens(prompt);
        int completionTokens = estimateTokens(content);
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("prompt_tokens", promptTokens);
        usage.put("completion_tokens", completionTokens);
        usage.put("total_tokens", promptTokens + completionTokens);
        Map<String, Object> message = new LinkedHashMap<>();
        message.put("role", "assistant");
        message.put("content", content);
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("message", message);
        choice.put("finish_reason", "stop");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("object", "chat.completion");
        out.put("created", created);
        out.put("model", model);
        out.put("choices", List.of(choice));
        out.put("usage", usage);
        return out;
    }

    /** 构造一个流式增量块，结束块携带 finish_reason 与用量信息。 */
    private static Map<String, Object> streamChunk(String id, long created, String model,
                                                   String delta, String finishReason,
                                                   Map<String, Object> usage) {
        Map<String, Object> message = new LinkedHashMap<>();
        if (delta != null) {
            message.put("role", "assistant");
            message.put("content", delta);
        }
        Map<String, Object> choice = new LinkedHashMap<>();
        choice.put("index", 0);
        choice.put("delta", message);
        choice.put("finish_reason", finishReason);
        Map<String, Object> chunk = new LinkedHashMap<>();
        chunk.put("id", id);
        chunk.put("object", "chat.completion.chunk");
        chunk.put("created", created);
        chunk.put("model", model);
        chunk.put("choices", List.of(choice));
        if (usage != null) {
            chunk.put("usage", usage);
        }
        return chunk;
    }

    /** 把智能助手逐行事件转成兼容协议的事件行，末尾追加结束标记。 */
    private static List<String> ndjsonToSseLines(List<String> events, String id, long created,
                                                 String model, String prompt) {
        List<String> lines = new ArrayList<>();
        StringBuilder reply = new StringBuilder();
        for (String raw : events) {
            if (raw == null || raw.isBlank()) {
                continue;
            }
            Map<String, Object> event;
            try {
                event = MAPPER.readValue(raw.trim(), new TypeReference<Map<String, Object>>() {});
            } catch (Exception ignored) {
                continue;
            }
            String type = str(event.get("type"));
            if ("assistant".equals(type) || "text".equals(type)) {
                String text = str(event.get("text"));
                if (!text.isEmpty()) {
                    reply.append(text);
                    lines.add(sseDataLine(streamChunk(id, created, model, text, null, null)));
                }
            } else if ("error".equals(type)) {
                String message = str(event.get("message"));
                String safe = businessSafeMessage(message.isEmpty()
                        ? "智能助手暂时无法回复，请稍后重试" : message);
                lines.add(sseDataLine(openaiErrorResponse("CHAT_FAILED", safe, "server_error")));
                lines.add(SSE_DONE);
                return lines;
            }
        }
        if (lines.isEmpty()) {
            lines.add(sseDataLine(streamChunk(id, created, model, "", null, null)));
        }
        int promptTokens = estimateTokens(prompt);
        int completionTokens = estimateTokens(reply.toString());
        Map<String, Object> usage = new LinkedHashMap<>();
        usage.put("prompt_tokens", promptTokens);
        usage.put("completion_tokens", completionTokens);
        usage.put("total_tokens", promptTokens + completionTokens);
        lines.add(sseDataLine(streamChunk(id, created, model, null, "stop", usage)));
        lines.add(SSE_DONE);
        return lines;
    }

    /** 包装为不带末尾换行的事件行。 */
    private static String sseDataLine(Map<String, Object> value) {
        try {
            return "data: " + MAPPER.writeValueAsString(value);
        } catch (Exception ignored) {
            return "data: " + openaiErrorResponse("CHAT_FAILED", "回复内容编码失败", "server_error");
        }
    }

    /** 把业务异常转成兼容协议的业务提示错误体。 */
    private static Map<String, Object> openaiError(ApiError error, String code) {
        String type = switch (error.status()) {
            case 400 -> "invalid_request_error";
            case 401, 403 -> "permission_error";
            case 404 -> "not_found_error";
            default -> "server_error";
        };
        String message = error.getMessage() == null || error.getMessage().isBlank()
                ? "智能助手暂时无法回复，请稍后重试" : businessSafeMessage(error.getMessage());
        return openaiErrorResponse(code, message, type);
    }

    /** 构造兼容协议错误体，消息中的密钥一律脱敏。 */
    private static Map<String, Object> openaiErrorResponse(String code, String message, String type) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("code", code);
        error.put("message", sanitizeError(message));
        error.put("type", type);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("error", error);
        return out;
    }

    /** 面向调用方的业务提示：先脱敏密钥，再拦截实现技术名词。 */
    public static String businessSafeMessage(String raw) {
        String safe = sanitizeError(raw == null ? "" : raw);
        String lower = safe.toLowerCase(Locale.ROOT);
        for (String word : TECH_WORDS) {
            if (lower.contains(word)) {
                return "智能助手暂时无法回复，请稍后重试";
            }
        }
        return safe;
    }

    /** 清理上游错误提示中的密钥片段。 */
    private static String sanitizeError(String raw) {
        String text = raw == null ? "" : raw;
        StringBuilder out = new StringBuilder(text.length());
        int i = 0;
        while (i < text.length()) {
            if (text.startsWith("sk-", i)) {
                int start = i;
                i += 3;
                while (i < text.length()
                        && (Character.isLetterOrDigit(text.charAt(i))
                        || text.charAt(i) == '-' || text.charAt(i) == '_')) {
                    i++;
                }
                if (i > start + 3) {
                    out.append("sk-[已隐藏]");
                } else {
                    out.append(text, start, i);
                }
            } else {
                int cp = text.codePointAt(i);
                out.appendCodePoint(cp);
                i += Character.charCount(cp);
            }
        }
        return out.toString();
    }

    /** 粗略估算用量，避免对外暴露内部计费细节。 */
    private static int estimateTokens(String text) {
        int chars = text == null ? 0 : text.codePointCount(0, text.length());
        return chars == 0 ? 0 : (chars + 3) / 4;
    }

    // ---- 权限与辅助 ----

    /** 要求当前用户具备智能助手使用权限。 */
    private void requireUse(PermissionSnapshot user) {
        if (user == null || !user.hasPermission("ai:use")) {
            throw ApiError.forbidden("没有使用智能助手的权限");
        }
    }

    /** 从请求体中提取字符串字段。 */
    private static String optStr(Map<String, Object> body, String... keys) {
        for (String key : keys) {
            String value = str(body.get(key));
            if (!value.isEmpty()) {
                return value;
            }
        }
        return null;
    }

    /** 从请求体中提取布尔字段，兼容字符串取值。 */
    private static boolean optBool(Map<String, Object> body, boolean fallback, String... keys) {
        for (String key : keys) {
            Object value = body.get(key);
            if (value instanceof Boolean flag) {
                return flag;
            }
            if (value instanceof String string) {
                String lower = string.trim().toLowerCase(Locale.ROOT);
                if (List.of("true", "1", "yes").contains(lower)) {
                    return true;
                }
                if (List.of("false", "0", "no").contains(lower)) {
                    return false;
                }
            }
        }
        return fallback;
    }

    /** 安全读取文本；空值与 null 统一为空串。 */
    private static String str(Object raw) {
        return raw == null ? "" : String.valueOf(raw).trim();
    }

    /** 安全读取整数。 */
    private static int intOf(Object raw) {
        if (raw instanceof Number number) {
            return number.intValue();
        }
        try {
            return Integer.parseInt(str(raw));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    /** 归一化后的兼容协议对话请求。 */
    private record ParsedChat(String message, String model, String modelLabel, String runId,
                              List<String> attachments, boolean allowTools, String toolAccess,
                              boolean allowFileWrites, boolean deepThinking, String conversationId,
                              String ip) {
        /** 转成智能助手对话请求。 */
        AiService.ChatRequest chatRequest() {
            return new AiService.ChatRequest(message, model, runId, attachments, allowTools,
                    toolAccess, allowFileWrites, deepThinking, conversationId);
        }
    }
}
