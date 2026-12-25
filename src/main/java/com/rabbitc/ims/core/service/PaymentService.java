package com.rabbitc.ims.core.service;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.ModelPermission;
import com.rabbitc.ims.common.util.Redact;
import com.rabbitc.ims.db.query.Query;
import com.rabbitc.ims.security.PermissionSnapshot;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 支付服务：通道配置、服务端建单、局域网模拟收银台结算、订单状态机与退款审批。
 *
 * <p>所有金额以最小货币单位「分」由服务端按收费项目计算，订单归属一律来自登录身份；
 * 模拟支付只推进本地流水与订单状态，不调用外部通道、不产生真实资金结算。
 * 真实通道的异步通知必须先验签并核对金额，未开通时明确返回业务提示，
 * 绝不把浏览器回跳或手机页面显示当作入账依据，也不静默降级为模拟支付。
 */
@Service
public class PaymentService {

    /** 日志器，仅输出非敏感摘要。 */
    private static final Logger LOG = LoggerFactory.getLogger(PaymentService.class);
    /** 订单与模拟凭证默认有效期（分钟）。 */
    private static final int ORDER_TTL_MINUTES = 10;
    /** 币种固定为人民币。 */
    private static final String CURRENCY = "CNY";
    /** 支付配置在设置表中的键前缀。 */
    private static final String SETTING_PREFIX = "payment.cfg.";
    /** 单条设置值分片长度，兼容现有设置表列宽。 */
    private static final int SETTING_CHUNK_SIZE = 160;
    /** 真实通道未开通时的统一业务提示。 */
    public static final String NOT_OPEN_MESSAGE = "暂未开通在线支付，请联系管理员";
    /** 模拟收银台未开放时的统一业务提示。 */
    public static final String MOCK_CLOSED_MESSAGE = "模拟收银台暂未开放";
    /** 时间格式，与现网订单有效期字段一致。 */
    private static final DateTimeFormatter TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** JSON 读写器。 */
    private static final ObjectMapper MAPPER = new ObjectMapper();
    /** 密码学随机数发生器，用于一次性凭证与流水号。 */
    private static final SecureRandom RANDOM = new SecureRandom();

    /** 预置收费项目：(编码, 名称, 金额分, 免费额度, 业务类型, 排序号)。 */
    private static final String[][] PRODUCT_SEEDS = {
            {"SIMILARITY_EXTRA", "论文查重次数", "5000", "1", "SIMILARITY_QUOTA", "1"},
            {"URGENT_REVIEW", "加急评阅服务", "10000", "0", "URGENT_REVIEW", "2"},
            {"BINDING_COST", "论文装订工本费", "3000", "0", "BINDING_ORDER", "3"},
            {"EXTERNAL_BLIND_REVIEW", "校外盲审服务", "20000", "0", "EXTERNAL_REVIEW", "4"},
            {"SECOND_DEFENSE", "二次答辩申请", "8000", "0", "SECOND_DEFENSE", "5"}
    };

    /** 业务联动默认落点：(业务类型, 阶段码, 阶段名称, 流转状态, 节点序号)。 */
    private static final String[][] BIZ_EFFECTS = {
            {"SIMILARITY_QUOTA", "SIMILARITY_CHECK", "查重次数加购", "PAID", "9"},
            {"URGENT_REVIEW", "REVIEWER_SCORE", "加急评阅", "URGENT", "10"},
            {"BINDING_ORDER", "BINDING_ORDER", "论文装订工单", "PENDING", "11"},
            {"EXTERNAL_REVIEW", "EXTERNAL_BLIND_REVIEW", "校外盲审任务", "ASSIGNED", "10"},
            {"SECOND_DEFENSE", "SECOND_DEFENSE", "二次答辩资格", "QUALIFIED", "12"}
    };

    /** 数据库执行器。 */
    private final DbExecutor db;
    /** 二维码生成服务。 */
    private final PaymentQrCodeService qrCodeService;
    /** 内部模型元数据集合。 */
    private final Map<String, ModelMeta> metas;
    /** 配置缺省通道模式。 */
    private volatile String defaultMode = "MOCK";
    /** 配置缺省局域网地址。 */
    private volatile String defaultMockBaseUrl = "";
    /** 由部署密钥派生的本地加密主密钥。 */
    private volatile byte[] vaultKey = new byte[32];
    /** 是否已配置部署密钥，决定能否启用实际支付通道。 */
    private volatile boolean secretReady;

    /**
     * 构造支付服务，按模型注册表取内部支付表与设置表元数据。
     *
     * @param db 数据库执行器
     * @param crud 通用 CRUD 服务，用于读取内部模型元数据
     * @param qrCodeService 二维码生成服务
     */
    public PaymentService(DbExecutor db, CrudService crud, PaymentQrCodeService qrCodeService) {
        this.db = db;
        this.qrCodeService = qrCodeService;
        var registry = crud.registry();
        this.metas = Map.of(
                "setting", registry.requireInternal("sysSetting"),
                "product", registry.requireInternal("payProduct"),
                "order", registry.requireInternal("payOrder"),
                "transaction", registry.requireInternal("payTransaction"),
                "refund", registry.requireInternal("payRefund"),
                "progress", registry.requireInternal("disProgress"),
                "event", registry.requireInternal("businessEvent"),
                "audit", registry.requireInternal("auditLog")
        );
        deriveKey("");
    }

    /**
     * 由启动装配下发通道缺省值与部署密钥；密钥只参与本地派生，不落库也不进日志。
     *
     * @param mode 缺省通道模式
     * @param mockBaseUrl 缺省模拟收银台基础地址
     * @param secret 部署密钥
     */
    public void configure(String mode, String mockBaseUrl, String secret) {
        this.defaultMode = parseMode(mode).equals("MOCK") ? "MOCK" : parseMode(mode);
        this.defaultMockBaseUrl = mockBaseUrl == null ? "" : mockBaseUrl.trim();
        deriveKey(secret == null ? "" : secret);
    }

    /** 返回本地加密主密钥是否具备部署密钥。 */
    public boolean secretReady() {
        return secretReady;
    }

    // ---- 配置与凭据 ----

    /** 读取脱敏后的支付通道配置，凭据只显示尾部，不返回明文。 */
    public Map<String, Object> getSettings() {
        Map<String, Object> settings = loadSettings();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("mode", settings.getOrDefault("mode", "MOCK"));
        out.put("mockBaseUrl", settings.getOrDefault("mockBaseUrl", ""));
        out.put("wechat", maskCredentialMap(mapOf(settings.get("wechat"))));
        out.put("alipay", maskCredentialMap(mapOf(settings.get("alipay"))));
        out.put("effects", settings.getOrDefault("effects", Map.of()));
        out.put("realPayAvailable", false);
        return out;
    }

    /**
     * 保存支付通道配置：管理端管理员身份可操作，凭据加密后分片写入设置表。
     *
     * @param user 当前管理端权限快照
     * @param body 配置输入
     * @param ip 来源地址
     * @return 脱敏后的配置视图
     */
    @Transactional
    public Map<String, Object> saveSettings(PermissionSnapshot user, Map<String, Object> body, String ip) {
        // ---- 管理端权限校验与请求体检查 ----
        requireAdmin(user);
        if (body == null) {
            throw ApiError.badRequest("请求内容不正确");
        }
        // ---- 配置字段逐项校验与合并 ----
        Map<String, Object> current = loadSettings();
        if (body.containsKey("mode") && body.get("mode") != null) {
            String mode = parseMode(String.valueOf(body.get("mode")));
            if (!Set.of("MOCK", "WECHAT", "ALIPAY").contains(mode)) {
                throw ApiError.badRequest("支付通道选择不正确");
            }
            current.put("mode", mode);
        }
        if (body.containsKey("mockBaseUrl")) {
            String base = str(body.get("mockBaseUrl")).trim();
            if (base.length() > 200 || !isSafeHostUrl(base)) {
                throw ApiError.badRequest("模拟收银台地址格式不正确");
            }
            current.put("mockBaseUrl", base);
        }
        for (String field : List.of("wechat", "alipay")) {
            Map<String, Object> incoming = mapOf(body.get(field));
            if (!incoming.isEmpty()) {
                Map<String, Object> target = new LinkedHashMap<>(mapOf(current.get(field)));
                for (Map.Entry<String, Object> entry : incoming.entrySet()) {
                    String key = entry.getKey();
                    if (key.length() > 40) {
                        throw ApiError.badRequest("配置项名称过长");
                    }
                    String text = str(entry.getValue()).trim();
                    if (text.length() > 2048) {
                        throw ApiError.badRequest("凭据内容过长");
                    }
                    if (text.isEmpty()) {
                        target.remove(key);
                    } else {
                        target.put(key, text);
                    }
                }
                current.put(field, target);
            }
        }
        if (body.containsKey("effects") && body.get("effects") instanceof Map<?, ?> effects) {
            Map<String, Object> target = new LinkedHashMap<>(mapOf(current.get("effects")));
            for (Map.Entry<?, ?> entry : effects.entrySet()) {
                Map<String, Object> mapping = mapOf(entry.getValue());
                for (String key : List.of("model", "field", "whereField")) {
                    if (str(mapping.get(key)).length() > 64) {
                        throw ApiError.badRequest("权益发放配置过长");
                    }
                }
                target.put(String.valueOf(entry.getKey()), mapping);
            }
            current.put("effects", target);
        }
        // ---- 实际通道启用的部署密钥与商户凭据校验 ----
        String mode = parseMode(str(current.get("mode")));
        if (!"MOCK".equals(mode)) {
            if (!secretReady) {
                throw ApiError.badRequest("请先配置服务密钥，再启用实际支付通道");
            }
            Map<String, Object> target = mapOf(current.get("WECHAT".equals(mode) ? "wechat" : "alipay"));
            List<String> required = "WECHAT".equals(mode)
                    ? List.of("mchId", "appId", "apiV3Key", "serialNo", "privateKey")
                    : List.of("appId", "privateKey", "alipayPublicKey");
            for (String key : required) {
                if (str(target.get(key)).isBlank()) {
                    throw ApiError.badRequest("实际支付通道的商户凭据不完整，暂不能启用");
                }
            }
        }
        // ---- 加密分片重建设置表记录 ----
        String encrypted = encrypt(writeJson(current));
        Query delete = q("setting");
        delete.whereValue("settingKey", com.rabbitc.ims.common.meta.OperatorType.STARTS_WITH, SETTING_PREFIX);
        for (Map<String, Object> row : db.selectAll(delete)) {
            db.delete(metas.get("setting"), str(row.get("id")));
        }
        int index = 0;
        for (int offset = 0; offset < encrypted.length(); offset += SETTING_CHUNK_SIZE) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("settingKey", String.format(Locale.ROOT, "%s%04d", SETTING_PREFIX, index++));
            row.put("settingValue", encrypted.substring(offset, Math.min(encrypted.length(), offset + SETTING_CHUNK_SIZE)));
            row.put("updatedAt", nowText());
            db.insert(metas.get("setting"), row);
        }
        // ---- 审计留痕与脱敏配置回显 ----
        audit(user, "修改", "支付配置", "", "支付通道：" + mode, ip, true);
        return getSettings();
    }

    /** 当前是否为模拟支付模式。 */
    public boolean isMockMode() {
        return "MOCK".equals(parseMode(str(loadSettings().get("mode"))));
    }

    /** 仅允许模拟支付模式访问模拟收银台接口。 */
    private void requireMockMode() {
        if (!isMockMode()) {
            throw ApiError.notFound(MOCK_CLOSED_MESSAGE);
        }
    }

    /** 按设置键前缀读取并拼接加密分片后解密；无记录时返回默认配置。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> loadSettings() {
        Query query = q("setting");
        query.whereValue("settingKey", com.rabbitc.ims.common.meta.OperatorType.STARTS_WITH, SETTING_PREFIX);
        query.orderBy("settingKey", false);
        List<Map<String, Object>> rows = db.selectAll(query);
        if (rows.isEmpty()) {
            Map<String, Object> defaults = new LinkedHashMap<>();
            defaults.put("mode", defaultMode);
            defaults.put("mockBaseUrl", defaultMockBaseUrl);
            defaults.put("wechat", new LinkedHashMap<String, Object>());
            defaults.put("alipay", new LinkedHashMap<String, Object>());
            defaults.put("effects", new LinkedHashMap<String, Object>());
            return defaults;
        }
        StringBuilder sealed = new StringBuilder();
        for (Map<String, Object> row : rows) {
            sealed.append(str(row.get("settingValue")));
        }
        String raw = decrypt(sealed.toString());
        try {
            Map<String, Object> parsed = MAPPER.readValue(raw, new TypeReference<>() {});
            return parsed == null ? new LinkedHashMap<>() : parsed;
        } catch (Exception ignored) {
            return new LinkedHashMap<>();
        }
    }

    // ---- 收费项目与用户侧订单 ----

    /** 补齐预置收费项目；已存在的项目不覆盖管理端调整后的金额与状态。 */
    public void ensureProducts() {
        Set<String> codes = new java.util.HashSet<>();
        for (Map<String, Object> row : db.selectAll(q("product"))) {
            codes.add(str(row.get("code")));
        }
        for (String[] seed : PRODUCT_SEEDS) {
            if (codes.contains(seed[0])) {
                continue;
            }
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("code", seed[0]);
            row.put("name", seed[1]);
            row.put("amountCents", Long.parseLong(seed[2]));
            row.put("freeQuota", Integer.parseInt(seed[3]));
            row.put("bizType", seed[4]);
            row.put("enabled", true);
            row.put("sortNo", Integer.parseInt(seed[5]));
            db.insert(metas.get("product"), row);
        }
    }

    /** 列出启用的收费项目，金额同时返回分与元两种可读形式。 */
    public Map<String, Object> products(String portal) {
        ensureProducts();
        Query query = q("product");
        query.whereEq("enabled", true);
        query.orderBy("sortNo", false);
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map<String, Object> row : db.selectAll(query)) {
            Map<String, Object> business = db.toBusinessRow(metas.get("product"), row);
            long cents = longVal(business, "amountCents");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", business.get("id"));
            item.put("code", business.get("code"));
            item.put("name", business.get("name"));
            item.put("amountCents", cents);
            item.put("amountYuan", amountYuan(cents));
            item.put("freeQuota", business.get("freeQuota"));
            item.put("bizType", business.get("bizType"));
            item.put("currency", CURRENCY);
            items.add(item);
        }
        return Map.of("items", items);
    }

    /**
     * 服务端建单：金额、商户订单号与归属全部由服务端计算注入。
     *
     * @param portal 入口编号
     * @param user 当前用户侧身份
     * @param productCode 收费项目编码
     * @param bizRefId 关联业务编号
     * @return 订单、一次性凭证与模拟收银台地址
     */
    @Transactional
    public Map<String, Object> createOrder(String portal, AiPortalAuthService.PortalIdentity user,
                                           String productCode, String bizRefId) {
        // ---- 通道模式与学生账户状态校验 ----
        if (!isMockMode()) {
            throw ApiError.internal(NOT_OPEN_MESSAGE);
        }
        if (AiPortalAuthService.PORTAL_STUDENT.equals(portal)
                && !AiPortalAuthService.STUDENT_STUDYING.equals(user.status())) {
            throw ApiError.forbidden("当前状态不可发起缴费");
        }
        String code = str(productCode).trim();
        String bizRef = str(bizRefId).trim();
        if (code.isEmpty() || bizRef.isEmpty()) {
            throw ApiError.badRequest("请选择收费项目并填写关联业务");
        }
        // ---- 收费项目查询与服务端金额确定 ----
        ensureProducts();
        Query pq = q("product");
        pq.whereEq("code", code);
        pq.whereEq("enabled", true);
        List<Map<String, Object>> found = db.selectAll(pq);
        if (found.isEmpty()) {
            throw ApiError.notFound("收费项目不存在或已停用");
        }
        Map<String, Object> product = db.toBusinessRow(metas.get("product"), found.getFirst());
        String productId = str(product.get("id"));
        long amountCents = longVal(product, "amountCents");
        if (amountCents < 0) {
            throw ApiError.internal("收费金额配置有误");
        }
        // ---- 已缴费业务的重复下单拦截 ----
        Query dup = q("order");
        dup.whereEq("portal", portal);
        dup.whereEq("userId", user.id());
        dup.whereEq("productId", productId);
        dup.whereEq("bizRefId", bizRef);
        dup.whereEq("status", "PAID");
        if (!db.selectAll(dup).isEmpty()) {
            throw ApiError.conflict("该业务已完成缴费，请勿重复下单");
        }
        // ---- 订单落库与一次性凭证生成 ----
        String orderNo = makeSerial("P");
        String token = randomToken();
        String expireAt = LocalDateTime.now().plusMinutes(ORDER_TTL_MINUTES).format(TIME_FORMAT);
        Map<String, Object> orderRow = new LinkedHashMap<>();
        orderRow.put("orderNo", orderNo);
        orderRow.put("portal", portal);
        orderRow.put("userId", user.id());
        orderRow.put("profileId", user.profileId());
        orderRow.put("productId", productId);
        orderRow.put("bizRefId", bizRef);
        orderRow.put("amountCents", amountCents);
        orderRow.put("currency", CURRENCY);
        orderRow.put("status", "PENDING");
        orderRow.put("channel", "MOCK");
        orderRow.put("expireAt", expireAt);
        db.insert(metas.get("order"), orderRow);
        String orderId = str(orderRow.get("id"));
        // ---- 模拟待支付流水登记与建单审计 ----
        Map<String, Object> note = new LinkedHashMap<>();
        note.put("kind", "MOCK_CASHIER");
        note.put("orderNo", orderNo);
        note.put("amountCents", amountCents);
        note.put("expireAt", expireAt);
        Map<String, Object> txRow = new LinkedHashMap<>();
        txRow.put("orderId", orderId);
        txRow.put("channel", "MOCK");
        txRow.put("tradeNo", orderNo);
        txRow.put("amountCents", amountCents);
        txRow.put("status", "PENDING");
        txRow.put("idempotencyKey", token);
        txRow.put("rawNote", toJson(note));
        txRow.put("createdAt", nowText());
        db.insert(metas.get("transaction"), txRow);
        audit(null, "创建缴费订单", "支付订单", orderId,
                "账号：" + user.account() + "，项目：" + code + "，业务类型：" + str(product.get("bizType"))
                        + "，金额：" + amountCents + "分", "-", true);

        // ---- 收银台地址与建单响应组装 ----
        Map<String, Object> order = orderRowById(orderId);
        String mockUrl = mockUrl(token, null);
        order.put("mockToken", token);
        order.put("mockPath", "/pay/mock/" + token);
        order.put("mockUrl", mockUrl);
        order.put("productName", str(product.get("name")));
        order.put("amountYuan", amountYuan(amountCents));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("order", order);
        result.put("mockToken", token);
        result.put("mockUrl", mockUrl);
        return result;
    }

    /** 用户侧分页查询本人缴费订单，按入口与账号强制隔离。 */
    public Map<String, Object> listOrders(String portal, AiPortalAuthService.PortalIdentity user,
                                          long page, long size, String host) {
        Map<String, Object> settings = loadSettings();
        Query query = q("order");
        query.whereEq("portal", portal);
        query.whereEq("userId", user.id());
        query.orderBy("expireAt", true);
        var paged = db.page(query, page, Math.min(100, Math.max(1, size)));
        Map<String, String> names = productNameMap();
        List<Map<String, Object>> items = decorateOrders(businessRows("order", paged.rows()), names, settings, host);
        return pageResult(items, paged.total(), paged.page(), paged.size(), paged.pages());
    }

    /** 用户侧查询本人订单状态，不采信浏览器回跳。 */
    public Map<String, Object> orderStatus(String portal, AiPortalAuthService.PortalIdentity user,
                                           String orderId, String host) {
        Map<String, Object> settings = loadSettings();
        Map<String, Object> order = orderRowById(orderId);
        assertOwner(order, portal, user);
        Map<String, String> names = productNameMap();
        List<Map<String, Object>> items = decorateOrders(List.of(order), names, settings, host);
        return items.getFirst();
    }

    /** 用户侧取消未支付订单，同时作废对应的一次性凭证。 */
    @Transactional
    public Map<String, Object> cancelOrder(String portal, AiPortalAuthService.PortalIdentity user,
                                           String orderId, String ip) {
        Map<String, Object> order = orderRowById(orderId);
        assertOwner(order, portal, user);
        if (!"PENDING".equals(str(order.get("status")))) {
            throw ApiError.conflict("当前订单状态不可取消");
        }
        db.update(metas.get("order"), orderId, Map.of("status", "CANCELLED"));
        Query pending = q("transaction");
        pending.whereEq("orderId", orderId);
        pending.whereEq("status", "PENDING");
        for (Map<String, Object> raw : db.selectAll(pending)) {
            Map<String, Object> tx = db.toBusinessRow(metas.get("transaction"), raw);
            db.update(metas.get("transaction"), str(tx.get("id")), Map.of("status", "FAILED"));
        }
        audit(null, "取消缴费订单", "支付订单", orderId, "账号：" + user.account(), ip, true);
        return Map.of("id", orderId, "status", "CANCELLED");
    }

    /** 管理端查看全量缴费订单，支持分页与状态筛选。 */
    public Map<String, Object> listAdminOrders(long page, long size, String status) {
        Map<String, Object> settings = loadSettings();
        Query query = q("order");
        if (status != null && !status.isBlank()) {
            query.whereEq("status", status.trim());
        }
        query.orderBy("expireAt", true);
        var paged = db.page(query, page, Math.min(100, Math.max(1, size)));
        Map<String, String> names = productNameMap();
        List<Map<String, Object>> items = decorateOrders(businessRows("order", paged.rows()), names, settings, null);
        return pageResult(items, paged.total(), paged.page(), paged.size(), paged.pages());
    }

    /** 凭一次性凭证读取手机端收银台展示信息，不依赖登录态。 */
    public Map<String, Object> mockPageInfo(String token) {
        // ---- 模拟模式与凭证格式校验 ----
        requireMockMode();
        if (!isValidToken(token)) {
            throw ApiError.notFound("支付凭证不存在或已失效");
        }
        // ---- 待支付流水与凭证有效期校验 ----
        Query query = q("transaction");
        query.whereEq("idempotencyKey", token);
        query.whereEq("channel", "MOCK");
        query.whereEq("status", "PENDING");
        List<Map<String, Object>> found = db.selectAll(query);
        if (found.isEmpty()) {
            throw ApiError.notFound("支付凭证不存在或已失效");
        }
        Map<String, Object> tx = db.toBusinessRow(metas.get("transaction"), found.getFirst());
        Map<String, Object> note = parseNote(tx);
        LocalDateTime expireAt = parseDateTime(str(note.get("expireAt")));
        if (expireAt == null || LocalDateTime.now().isAfter(expireAt)) {
            throw ApiError.notFound("支付凭证已失效，请重新生成二维码");
        }
        // ---- 订单状态、通道与金额一致性校验 ----
        String orderId = str(tx.get("orderId"));
        Map<String, Object> order = orderRowById(orderId);
        if (!"PENDING".equals(str(order.get("status"))) || !"MOCK".equals(str(order.get("channel")))
                || longVal(order, "amountCents") != longVal(tx, "amountCents")) {
            throw ApiError.notFound("支付凭证不存在或已失效");
        }
        // ---- 收银台展示字段与回调路径组装 ----
        Map<String, Object> productRaw = db.findById(metas.get("product"), str(order.get("productId")));
        String name = productRaw == null ? "" : str(db.toBusinessRow(metas.get("product"), productRaw).get("name"));
        long cents = longVal(order, "amountCents");
        String encoded = urlEncode(token);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("token", token);
        out.put("orderNo", str(order.get("orderNo")));
        out.put("amountCents", cents);
        out.put("amountYuan", amountYuan(cents));
        out.put("currency", CURRENCY);
        out.put("productName", name);
        out.put("description", name);
        out.put("portal", str(order.get("portal")));
        out.put("status", "PENDING");
        out.put("expireAt", expireAt.format(TIME_FORMAT));
        out.put("completePath", "/api/pay/mock/" + encoded + "/complete");
        out.put("failPath", "/api/pay/mock/" + encoded + "/fail");
        out.put("resultSuccessPath", "/pay/mock/" + encoded + "?result=success");
        out.put("resultFailPath", "/pay/mock/" + encoded + "?result=failed");
        return out;
    }

    /** 手机端点击「模拟支付完成」：校验凭证、流水与订单后推进为已支付并发放权益。 */
    @Transactional
    public Map<String, Object> completeMock(String token, String ip) {
        return settleMock(token, true, ip);
    }

    /** 手机端点击「模拟支付失败」：记录失败状态，不改变订单应付金额。 */
    @Transactional
    public Map<String, Object> failMock(String token, String ip) {
        return settleMock(token, false, ip);
    }

    /** 模拟支付结算：以凭证与订单状态校验保证并发下只有一次成功入账。 */
    private synchronized Map<String, Object> settleMock(String token, boolean success, String ip) {
        // ---- 模拟模式与凭证格式校验 ----
        requireMockMode();
        if (!isValidToken(token)) {
            throw ApiError.notFound("支付凭证不存在或已失效");
        }
        // ---- 待支付流水、有效期与订单一致性校验 ----
        Query txQuery = q("transaction");
        txQuery.whereEq("idempotencyKey", token);
        txQuery.whereEq("channel", "MOCK");
        List<Map<String, Object>> txRows = db.selectAll(txQuery);
        if (txRows.isEmpty()) {
            throw ApiError.notFound("支付凭证不存在或已失效");
        }
        Map<String, Object> tx = db.toBusinessRow(metas.get("transaction"), txRows.getFirst());
        if (!"PENDING".equals(str(tx.get("status")))) {
            throw ApiError.conflict("支付凭证已使用，请重新发起缴费");
        }
        Map<String, Object> note = parseNote(tx);
        LocalDateTime expireAt = parseDateTime(str(note.get("expireAt")));
        if (expireAt == null || LocalDateTime.now().isAfter(expireAt)) {
            throw ApiError.notFound("支付凭证已失效，请重新扫码");
        }
        String orderId = str(tx.get("orderId"));
        Map<String, Object> order = orderRowById(orderId);
        if (!"PENDING".equals(str(order.get("status"))) || !"MOCK".equals(str(order.get("channel")))
                || longVal(order, "amountCents") != longVal(tx, "amountCents")) {
            throw ApiError.conflict("订单状态已变更，请勿重复提交");
        }
        // ---- 流水状态与模拟交易号更新 ----
        long cents = longVal(order, "amountCents");
        String orderNo = str(order.get("orderNo"));
        String txStatus = success ? "SUCCESS" : "FAILED";
        String tradeNo = success ? makeSerial("M") : str(tx.get("tradeNo"));
        note.put("kind", "MOCK_PAYMENT");
        note.put("result", txStatus);
        note.put("tradeNo", tradeNo);
        db.update(metas.get("transaction"), str(tx.get("id")), Map.of(
                "status", txStatus, "tradeNo", tradeNo, "rawNote", toJson(note)
        ));
        // ---- 订单状态推进与支付成功权益发放 ----
        if (success) {
            db.update(metas.get("order"), orderId, Map.of("status", "PAID", "paidAt", nowText()));
            applyBusinessEffect(order);
        } else {
            db.update(metas.get("order"), orderId, Map.of("status", "FAILED"));
        }
        // ---- 结算审计与结果汇总 ----
        audit(null, success ? "模拟支付完成" : "模拟支付失败", "支付订单", orderId,
                "订单号：" + orderNo + "，金额：" + cents + "分，模拟流水：" + tradeNo, ip, success);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", success ? "PAID" : "FAILED");
        out.put("orderId", orderId);
        out.put("orderNo", orderNo);
        out.put("amountCents", cents);
        out.put("amountYuan", amountYuan(cents));
        out.put("tradeNo", tradeNo);
        out.put("channel", "MOCK");
        out.put("message", success ? "模拟支付已完成，未产生真实扣款" : "模拟支付未完成");
        out.put("resultPath", "/pay/mock/" + urlEncode(token) + "?result=" + (success ? "success" : "failed"));
        return out;
    }

    // ---- 实际支付回调与退款审批 ----

    /** 微信支付异步通知骨架：仅实际模式开放，先验签再核对金额，未开通时不伪装成功。 */
    public Map<String, Object> verifyWechatNotify(Map<String, String> headers, byte[] body) {
        if (!"WECHAT".equals(parseMode(str(loadSettings().get("mode"))))) {
            throw ApiError.notFound("通知地址不存在");
        }
        return notifySkeleton(headers.get("wechatpay-signature") != null
                ? headers.get("wechatpay-signature") : headers.get("signature"), body);
    }

    /** 支付宝异步通知骨架：仅实际模式开放，先验签再核对金额，未开通时不伪装成功。 */
    public Map<String, Object> verifyAlipayNotify(Map<String, String> headers, byte[] body) {
        if (!"ALIPAY".equals(parseMode(str(loadSettings().get("mode"))))) {
            throw ApiError.notFound("通知地址不存在");
        }
        return notifySkeleton(headers.get("sign") != null ? headers.get("sign") : headers.get("signature"), body);
    }

    /** 回调核对骨架：缺少签名或内容直接拒绝；验签通过前绝不入账。 */
    private Map<String, Object> notifySkeleton(String signature, byte[] body) {
        if (signature == null || signature.isBlank() || body == null || body.length == 0) {
            throw ApiError.badRequest("通知内容不完整");
        }
        throw ApiError.internal(NOT_OPEN_MESSAGE);
    }

    /**
     * 审批退款申请：需要管理员等级与退款业务权限，审批通过后同步订单与流水状态。
     *
     * @param user 当前管理端权限快照
     * @param refundId 退款记录主键
     * @param approve 是否同意
     * @param ip 来源地址
     * @return 更新后的退款记录
     */
    @Transactional
    public Map<String, Object> approveRefund(PermissionSnapshot user, String refundId, boolean approve, String ip) {
        requireAdmin(user);
        if (!user.levelGranted(ModelPermission.SUPER_ADMIN) && !user.hasPermission("payment:refund")) {
            throw ApiError.forbidden("没有审批退款的权限");
        }
        Map<String, Object> refund = orderRowOf("refund", refundId);
        if (!"PENDING".equals(str(refund.get("status")))) {
            throw ApiError.conflict("退款申请状态已变更，请刷新后重试");
        }
        String orderId = str(refund.get("orderId"));
        Map<String, Object> order = orderRowById(orderId);
        if (!"PAID".equals(str(order.get("status")))) {
            throw ApiError.conflict("订单当前状态不可退款");
        }
        if (longVal(refund, "amountCents") > longVal(order, "amountCents")) {
            throw ApiError.badRequest("退款金额超过订单实付金额");
        }
        String status = approve ? "APPROVED" : "REJECTED";
        db.update(metas.get("refund"), refundId, Map.of("status", status));
        if (approve) {
            db.update(metas.get("order"), orderId, Map.of("status", "REFUNDED"));
            Map<String, Object> txRow = new LinkedHashMap<>();
            txRow.put("orderId", orderId);
            txRow.put("channel", str(order.get("channel")));
            txRow.put("tradeNo", makeSerial("R"));
            txRow.put("amountCents", longVal(refund, "amountCents"));
            txRow.put("status", "REFUNDED");
            txRow.put("idempotencyKey", refundId);
            txRow.put("rawNote", "退款审批通过");
            txRow.put("createdAt", nowText());
            db.insert(metas.get("transaction"), txRow);
        }
        audit(user, approve ? "同意退款" : "驳回退款", "退款记录", refundId,
                "订单号：" + str(order.get("orderNo")), ip, approve);
        Map<String, Object> updated = orderRowOf("refund", refundId);
        return updated;
    }

    // ---- 页面渲染与安全处理 ----

    /** 收银台响应头：禁止缓存、禁止嗅探并限制脚本与表单来源。 */
    public static Map<String, String> mockPageHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "text/html; charset=utf-8");
        headers.put("Cache-Control", "no-store");
        headers.put("X-Content-Type-Options", "nosniff");
        headers.put("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; "
                + "script-src 'unsafe-inline'; form-action 'self'; base-uri 'none'; frame-ancestors 'none'");
        return headers;
    }

    /** 二维码响应头：禁止缓存并禁止内容嗅探。 */
    public static Map<String, String> qrCodeHeaders() {
        Map<String, String> headers = new LinkedHashMap<>();
        headers.put("Content-Type", "image/svg+xml; charset=utf-8");
        headers.put("Cache-Control", "no-store");
        headers.put("X-Content-Type-Options", "nosniff");
        headers.put("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'");
        return headers;
    }

    /** 为订单生成手机端可扫描的局域网收银台二维码矢量图。 */
    public String qrCodeSvg(String portal, AiPortalAuthService.PortalIdentity user,
                            String orderId, String host) {
        requireMockMode();
        Map<String, Object> order = orderStatus(portal, user, orderId, host);
        String token = str(order.get("mockToken"));
        if (token.isEmpty()) {
            throw ApiError.notFound("当前订单没有可用的支付二维码");
        }
        return qrCodeService.svg(mockUrl(token, host));
    }

    /** 渲染手机端模拟收银台页面；所有展示字段与跳转路径均经过转义与白名单校验。 */
    public static String renderMockPage(Map<String, Object> info, String result) {
        // ---- 展示字段 HTML 转义与回调路径白名单过滤 ----
        String orderNo = escapeHtml(str(info.get("orderNo")));
        String amount = escapeHtml(str(info.get("amountYuan")));
        String description = escapeHtml(str(info.get("description")));
        String expireAt = escapeHtml(str(info.get("expireAt")));
        String completePath = safePath(str(info.get("completePath")));
        String failPath = safePath(str(info.get("failPath")));
        String successPath = safePath(str(info.get("resultSuccessPath")));
        String failResultPath = safePath(str(info.get("resultFailPath")));

        // ---- 按结算结果分支生成操作区与提交脚本 ----
        String panel;
        String script;
        if ("success".equals(result)) {
            panel = "<div class=\"result ok\"><h2>模拟支付已完成</h2><p>订单 " + orderNo
                    + " 已按应付金额完成模拟入账，未产生真实扣款。</p><a class=\"back\" href=\""
                    + successPath + "\">返回商户结果页</a></div>";
            script = "";
        } else if ("failed".equals(result)) {
            panel = "<div class=\"result warn\"><h2>模拟支付未完成</h2><p>订单 " + orderNo
                    + " 未入账，可返回原页面重新发起。</p><a class=\"back\" href=\""
                    + failResultPath + "\">返回原页面</a></div>";
            script = "";
        } else {
            panel = "<div class=\"actions\"><button id=\"okBtn\" type=\"button\" class=\"primary\" data-url=\""
                    + completePath + "\">模拟支付完成</button><button id=\"failBtn\" type=\"button\" class=\"secondary\" data-url=\""
                    + failPath + "\">模拟支付失败</button><p id=\"err\" class=\"error\" role=\"alert\"></p></div>";
            script = "<script>\n(function(){\nvar ok=document.getElementById('okBtn'),bad=document.getElementById('failBtn'),err=document.getElementById('err');\n"
                    + "function submit(url,done){err.textContent='';fetch(url,{method:'POST',headers:{'Accept':'application/json'}})"
                    + ".then(function(r){return r.json().then(function(d){return {ok:r.ok,data:d};});})"
                    + ".then(function(res){if(res.ok){window.location.assign(done);}else{err.textContent=(res.data&&res.data.message)?res.data.message:'操作未完成，请稍后重试';}})"
                    + ".catch(function(){err.textContent='网络繁忙，请稍后重试';});}\n"
                    + "ok.addEventListener('click',function(){submit(ok.getAttribute('data-url'),'" + successPath + "');});\n"
                    + "bad.addEventListener('click',function(){submit(bad.getAttribute('data-url'),'" + failResultPath + "');});\n"
                    + "})();\n</script>";
        }
        // ---- 页面骨架、样式与订单明细拼接 ----
        return "<!DOCTYPE html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">"
                + "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">"
                + "<title>模拟支付收银台</title><style>"
                + "body{margin:0;font-family:system-ui,-apple-system,'Microsoft YaHei',sans-serif;background:#f3f5f8;color:#1f2937;}"
                + "main{max-width:420px;margin:32px auto;padding:20px;background:#fff;border-radius:14px;box-shadow:0 6px 24px rgba(0,0,0,.06);}"
                + ".tag{display:inline-block;padding:4px 10px;border-radius:999px;background:#fff4e5;color:#9a5b00;font-size:13px;font-weight:600;}"
                + "h1{font-size:20px;margin:14px 0 4px;}.hint{color:#6b7280;font-size:13px;margin:0 0 18px;}dl{margin:0;}"
                + "div.row{display:flex;justify-content:space-between;gap:12px;padding:11px 0;border-top:1px solid #eef0f3;font-size:14px;}"
                + "dt{color:#6b7280;}dd{margin:0;font-weight:600;text-align:right;word-break:break-all;}"
                + "dd.amount{font-size:24px;color:#d13b28;}.actions{margin-top:22px;display:grid;gap:10px;}"
                + "button{padding:12px 16px;border:0;border-radius:9px;font-size:15px;font-weight:600;cursor:pointer;}"
                + ".primary{background:#d13b28;color:#fff;}.secondary{background:#eef0f3;color:#374151;}"
                + ".error{color:#d13b28;font-size:13px;min-height:18px;margin:0;}.result{margin-top:22px;padding:18px;border-radius:10px;}"
                + ".ok{background:#ecfdf3;color:#166534;}.warn{background:#fff4e5;color:#9a5b00;}"
                + ".result h2{font-size:18px;margin:0 0 8px;}.result p{font-size:14px;margin:0 0 14px;}"
                + ".back{display:inline-block;padding:9px 14px;border-radius:8px;background:#1f2937;color:#fff;text-decoration:none;font-size:14px;}"
                + "</style></head><body><main><span class=\"tag\">模拟支付</span><h1>模拟支付收银台</h1>"
                + "<p class=\"hint\">仅用于局域网联调演示，不会产生真实扣款。</p><dl>"
                + "<div class=\"row\"><dt>收费项目</dt><dd>" + description + "</dd></div>"
                + "<div class=\"row\"><dt>订单号</dt><dd>" + orderNo + "</dd></div>"
                + "<div class=\"row\"><dt>应付金额</dt><dd class=\"amount\">" + amount + " 元</dd></div>"
                + "<div class=\"row\"><dt>有效期至</dt><dd>" + expireAt + "</dd></div></dl>"
                + panel + "</main>" + script + "</body></html>";
    }

    /** HTML 文本与属性统一转义，杜绝动态内容注入页面。 */
    public static String escapeHtml(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length());
        for (int i = 0; i < raw.length(); i++) {
            switch (raw.charAt(i)) {
                case '&' -> out.append("&amp;");
                case '<' -> out.append("&lt;");
                case '>' -> out.append("&gt;");
                case '"' -> out.append("&quot;");
                case '\'' -> out.append("&#39;");
                default -> out.append(raw.charAt(i));
            }
        }
        return out.toString();
    }

    /** 仅保留站内路径允许的字符，防止跳转地址被篡改。 */
    public static String safePath(String raw) {
        String trimmed = raw == null ? "" : raw.trim();
        if (!trimmed.startsWith("/") || trimmed.startsWith("//")) {
            return "/";
        }
        for (int i = 0; i < trimmed.length(); i++) {
            char c = trimmed.charAt(i);
            boolean allowed = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || "/-_.?=&%".indexOf(c) >= 0;
            if (!allowed) {
                return "/";
            }
        }
        return trimmed;
    }

    // ---- 内部辅助 ----

    /** 构造模拟收银台地址：优先管理端配置的局域网地址，否则按当前请求主机推导。 */
    public String mockUrl(String token, String host) {
        String path = "/pay/mock/" + urlEncode(token == null ? "" : token);
        String base = str(loadSettings().get("mockBaseUrl")).trim();
        if (!base.isEmpty()) {
            return base.replaceAll("/+$", "") + path;
        }
        String safeHost = defaultMockBaseUrl.replaceAll("/+$", "");
        if (!safeHost.isEmpty()) {
            return safeHost + path;
        }
        String requestHost = host == null ? "" : host.trim();
        if (requestHost.isEmpty() || !isSafeHost(requestHost)) {
            requestHost = "127.0.0.1:8082";
        }
        return "http://" + requestHost + path;
    }

    /** 为客户端补全由管理端配置的局域网收银台地址。 */
    public String completeMockUrl(Map<String, Object> data, String host) {
        String token = str(data.get("mockToken"));
        if (token.isEmpty()) {
            return str(data.get("mockUrl"));
        }
        return mockUrl(token, host);
    }

    /** 校验订单属于当前入口与账号；不匹配时按不存在返回，防止枚举他人订单。 */
    private void assertOwner(Map<String, Object> order, String portal, AiPortalAuthService.PortalIdentity user) {
        if (!portal.equals(str(order.get("portal"))) || !user.id().equals(str(order.get("userId")))) {
            throw ApiError.notFound("订单不存在");
        }
    }

    /** 构造与当前数据库方言一致的查询。 */
    private Query q(String key) {
        return Query.withDialect(metas.get(key), db.dialect());
    }

    /** 按主键读取订单业务行。 */
    private Map<String, Object> orderRowById(String id) {
        return orderRowOf("order", id);
    }

    /** 按主键读取指定内部模型的业务行。 */
    private Map<String, Object> orderRowOf(String key, String id) {
        Map<String, Object> raw = db.findById(metas.get(key), id == null ? "" : id);
        if (raw == null) {
            throw ApiError.notFound("订单不存在");
        }
        return db.toBusinessRow(metas.get(key), raw);
    }

    /** 把物理列别名行还原为业务字段名列表。 */
    private List<Map<String, Object>> businessRows(String key, List<Map<String, Object>> rows) {
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            out.add(db.toBusinessRow(metas.get(key), row));
        }
        return out;
    }

    /** 构建项目编号到名称的映射，仅用于订单列表展示。 */
    private Map<String, String> productNameMap() {
        Map<String, String> out = new LinkedHashMap<>();
        for (Map<String, Object> row : db.selectAll(q("product"))) {
            Map<String, Object> product = db.toBusinessRow(metas.get("product"), row);
            out.put(str(product.get("id")), str(product.get("name")));
        }
        return out;
    }

    /** 为订单补充项目名称、元金额、可取消标记与当前可用的一次性凭证地址。 */
    private List<Map<String, Object>> decorateOrders(List<Map<String, Object>> rows, Map<String, String> names,
                                                     Map<String, Object> settings, String host) {
        List<Map<String, Object>> out = new ArrayList<>(rows.size());
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>(row);
            String id = str(item.get("id"));
            long cents = longVal(item, "amountCents");
            boolean mock = "MOCK".equals(str(item.get("channel")));
            boolean pending = "PENDING".equals(str(item.get("status")));
            item.put("productName", names.getOrDefault(str(item.get("productId")), ""));
            item.put("amountYuan", amountYuan(cents));
            item.put("isMock", mock);
            item.put("canCancel", pending);
            if (mock && pending) {
                String token = activeTokenForOrder(id);
                if (!token.isEmpty()) {
                    item.put("mockToken", token);
                    item.put("mockPath", "/pay/mock/" + token);
                    item.put("mockUrl", mockUrlFor(settings, token, host));
                }
            }
            out.add(item);
        }
        return out;
    }

    /** 查找订单尚未过期的模拟支付凭证；无有效凭证时返回空串。 */
    private String activeTokenForOrder(String orderId) {
        Query query = q("transaction");
        query.whereEq("orderId", orderId);
        query.whereEq("channel", "MOCK");
        query.whereEq("status", "PENDING");
        for (Map<String, Object> raw : db.selectAll(query)) {
            Map<String, Object> tx = db.toBusinessRow(metas.get("transaction"), raw);
            String token = str(tx.get("idempotencyKey"));
            LocalDateTime expireAt = parseDateTime(str(parseNote(tx).get("expireAt")));
            if (!token.isEmpty() && expireAt != null && !expireAt.isBefore(LocalDateTime.now())) {
                return token;
            }
        }
        return "";
    }

    /** 按已加载配置构造模拟收银台地址。 */
    private String mockUrlFor(Map<String, Object> settings, String token, String host) {
        String base = str(settings.get("mockBaseUrl")).trim();
        String path = "/pay/mock/" + urlEncode(token);
        if (!base.isEmpty()) {
            return base.replaceAll("/+$", "") + path;
        }
        return mockUrl(token, host);
    }

    /** 支付成功后按业务类型发放权益，并写入权益发放事件。 */
    private void applyBusinessEffect(Map<String, Object> order) {
        String profileId = str(order.get("profileId"));
        String bizRef = str(order.get("bizRefId"));
        String orderNo = str(order.get("orderNo"));
        String target = bizRef.isEmpty() ? profileId : bizRef;
        Map<String, Object> productRaw = db.findById(metas.get("product"), str(order.get("productId")));
        String bizType = productRaw == null ? ""
                : str(db.toBusinessRow(metas.get("product"), productRaw).get("bizType"));
        for (String[] effect : BIZ_EFFECTS) {
            if (!effect[0].equals(bizType)) {
                continue;
            }
            Map<String, Object> progress = new LinkedHashMap<>();
            progress.put("paperId", bizRef);
            progress.put("submitterId", profileId);
            progress.put("stageCode", effect[1]);
            progress.put("stageName", effect[2]);
            progress.put("status", effect[3]);
            progress.put("stepNo", Integer.parseInt(effect[4]));
            progress.put("version", 1);
            progress.put("comment", "缴费权益已发放，订单号：" + orderNo);
            progress.put("submittedAt", nowText());
            try {
                db.insert(metas.get("progress"), progress);
            } catch (RuntimeException e) {
                LOG.warn("权益发放过程记录写入失败，已降级跳过：{}", Redact.redact(e.getMessage()));
            }
            break;
        }
        Map<String, Object> event = new LinkedHashMap<>();
        event.put("model", bizType.isEmpty() ? "PAYMENT" : bizType);
        event.put("action", "PAYMENT_ENTITLEMENT");
        event.put("recordId", target);
        event.put("occurredAt", nowText());
        try {
            db.insert(metas.get("event"), event);
        } catch (RuntimeException e) {
            LOG.warn("权益发放事件写入失败，已降级跳过：{}", Redact.redact(e.getMessage()));
        }
    }

    /** 记录支付操作审计，审计失败不回滚业务。 */
    private void audit(PermissionSnapshot user, String action, String model, String targetId,
                       String detail, String ip, boolean success) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("action", action);
        row.put("model", model);
        row.put("targetId", targetId);
        row.put("actorId", user == null ? "" : user.uid());
        row.put("detail", detail);
        row.put("ip", ip == null ? "-" : ip);
        row.put("createdAt", nowText());
        try {
            db.insert(metas.get("audit"), row);
        } catch (RuntimeException e) {
            LOG.warn("支付审计写入失败，已降级跳过：{}", Redact.redact(e.getMessage()));
        }
    }

    /** 校验管理端管理员等级。 */
    private void requireAdmin(PermissionSnapshot user) {
        if (user == null || !user.isAdminLevel()) {
            throw ApiError.forbidden("没有查看支付管理的权限");
        }
    }

    /** 解析通道模式，未知值按模拟支付处理。 */
    public static String parseMode(String raw) {
        String upper = str(raw).trim().toUpperCase(Locale.ROOT);
        return Set.of("WECHAT", "ALIPAY").contains(upper) ? upper : "MOCK";
    }

    /** 解析流水的备注 JSON，格式异常时返回空对象。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> parseNote(Map<String, Object> tx) {
        String raw = str(tx.get("rawNote"));
        if (raw.isEmpty()) {
            return new LinkedHashMap<>();
        }
        try {
            Map<String, Object> parsed = MAPPER.readValue(raw, new TypeReference<>() {});
            return parsed == null ? new LinkedHashMap<>() : parsed;
        } catch (Exception ignored) {
            return new LinkedHashMap<>();
        }
    }

    /** 生成不含任何凭据的脱敏凭据映射。 */
    private static Map<String, Object> maskCredentialMap(Map<String, Object> map) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : List.of("mchId", "appId", "serialNo", "apiV3Key", "privateKey", "alipayPublicKey")) {
            if (map.containsKey(key)) {
                out.put(key, maskSecret(str(map.get(key))));
            }
        }
        return out;
    }

    /** 凭据脱敏：只保留后 4 位，长度不超过 4 时全部遮蔽。 */
    public static String maskSecret(String raw) {
        String text = str(raw).trim();
        return text.length() <= 4 ? "****" : "****" + text.substring(text.length() - 4);
    }

    /** 将分换算为「元.角分」展示串。 */
    public static String amountYuan(long cents) {
        return (cents / 100) + "." + String.format(Locale.ROOT, "%02d", Math.abs(cents) % 100);
    }

    /** 生成 32 字节密码学随机数的 URL 安全凭证。 */
    private static String randomToken() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    /** 生成带时间戳与随机后缀的商户订单号或模拟流水号。 */
    private static String makeSerial(String prefix) {
        byte[] bytes = new byte[6];
        RANDOM.nextBytes(bytes);
        StringBuilder hex = new StringBuilder(12);
        for (byte b : bytes) {
            hex.append(String.format(Locale.ROOT, "%02x", b & 0xff));
        }
        return prefix + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMddHHmmss")) + hex;
    }

    /** 校验一次性凭证格式，在查库前挡掉无效输入。 */
    public static boolean isValidToken(String token) {
        if (token == null || token.length() != 43) {
            return false;
        }
        for (int i = 0; i < token.length(); i++) {
            char c = token.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '-' || c == '_')) {
                return false;
            }
        }
        return true;
    }

    /** 按 RFC 3986 对凭证做 URL 编码。 */
    public static String urlEncode(String raw) {
        if (raw == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(raw.length());
        for (byte b : raw.getBytes(StandardCharsets.UTF_8)) {
            int value = b & 0xff;
            boolean safe = (value >= 'a' && value <= 'z') || (value >= 'A' && value <= 'Z')
                    || (value >= '0' && value <= '9') || "-_.~".indexOf(value) >= 0;
            if (safe) {
                out.append((char) value);
            } else {
                out.append(String.format(Locale.ROOT, "%%%02X", value));
            }
        }
        return out.toString();
    }

    /** 校验主机或 host:port 仅含安全字符且不含路径穿越。 */
    public static boolean isSafeHost(String host) {
        if (host == null || host.isEmpty() || host.length() > 128 || host.contains("..")) {
            return false;
        }
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || ".:-[]".indexOf(c) >= 0)) {
                return false;
            }
        }
        return true;
    }

    /** 校验管理端配置的收银台基础地址：允许为空或 http(s) 加安全主机。 */
    public static boolean isSafeHostUrl(String raw) {
        String trimmed = str(raw).trim();
        if (trimmed.isEmpty()) {
            return true;
        }
        String rest = trimmed.startsWith("http://") ? trimmed.substring(7)
                : trimmed.startsWith("https://") ? trimmed.substring(8) : null;
        if (rest == null) {
            return false;
        }
        int slash = rest.indexOf('/');
        return isSafeHost(slash < 0 ? rest : rest.substring(0, slash));
    }

    /** 解析 YYYY-MM-DD HH:MM:SS 格式的过期时间。 */
    private static LocalDateTime parseDateTime(String raw) {
        try {
            return LocalDateTime.parse(str(raw).trim(), TIME_FORMAT);
        } catch (RuntimeException ignored) {
            return null;
        }
    }

    /** 当前本地时间文本。 */
    private static String nowText() {
        return LocalDateTime.now().format(TIME_FORMAT);
    }

    /** 安全读取字符串值，null 转空串。 */
    public static String str(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 安全读取长整数，非法值返回 0。 */
    private static long longVal(Map<String, ?> row, String key) {
        Object value = row == null ? null : row.get(key);
        if (value instanceof Number number) {
            return number.longValue();
        }
        try {
            return Long.parseLong(str(value).trim());
        } catch (NumberFormatException ignored) {
            return 0L;
        }
    }

    /** 安全转为字符串映射。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> mapOf(Object value) {
        if (value instanceof Map<?, ?> map) {
            return (Map<String, Object>) map;
        }
        return new LinkedHashMap<>();
    }

    /** 组装分页结果对象。 */
    private static Map<String, Object> pageResult(List<Map<String, Object>> items, long total,
                                                  long page, long size, long pages) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("items", items);
        out.put("total", total);
        out.put("page", page);
        out.put("size", size);
        out.put("pages", pages);
        return out;
    }

    /** 序列化为紧凑 JSON 文本。 */
    private static String toJson(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception ignored) {
            return "{}";
        }
    }

    /** 读取紧凑 JSON 文本。 */
    private static String writeJson(Object value) {
        return toJson(value);
    }

    /** 由部署密钥派生 32 字节本地主密钥，保证密钥不落源码、不因重启变化。 */
    private void deriveKey(String secret) {
        secretReady = secret != null && !secret.isBlank();
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            vaultKey = digest.digest(("ims-payment-key-derive-v1:" + (secret == null ? "" : secret))
                    .getBytes(StandardCharsets.UTF_8));
        } catch (Exception ignored) {
            vaultKey = new byte[32];
        }
    }

    /** 用 AES-GCM 加密配置 JSON，输出「v1:」前缀的 Base64 串。 */
    private String encrypt(String plain) {
        try {
            byte[] nonce = new byte[12];
            RANDOM.nextBytes(nonce);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(vaultKey, "AES"),
                    new GCMParameterSpec(128, nonce));
            cipher.updateAAD("ims-payment-settings-v1".getBytes(StandardCharsets.UTF_8));
            byte[] sealed = cipher.doFinal(plain.getBytes(StandardCharsets.UTF_8));
            byte[] payload = new byte[nonce.length + sealed.length];
            System.arraycopy(nonce, 0, payload, 0, nonce.length);
            System.arraycopy(sealed, 0, payload, nonce.length, sealed.length);
            return "v1:" + Base64.getEncoder().encodeToString(payload);
        } catch (Exception e) {
            throw ApiError.internal("支付配置无法保存");
        }
    }

    /** 校验「v1:」前缀并解密配置；密钥不符或密文损坏时返回配置不可读。 */
    private String decrypt(String sealed) {
        try {
            if (!sealed.startsWith("v1:")) {
                throw ApiError.internal("支付配置无法读取，请联系管理员");
            }
            byte[] payload = Base64.getDecoder().decode(sealed.substring(3));
            if (payload.length < 29) {
                throw ApiError.internal("支付配置无法读取，请联系管理员");
            }
            byte[] nonce = new byte[12];
            System.arraycopy(payload, 0, nonce, 0, 12);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.DECRYPT_MODE, new SecretKeySpec(vaultKey, "AES"),
                    new GCMParameterSpec(128, nonce));
            cipher.updateAAD("ims-payment-settings-v1".getBytes(StandardCharsets.UTF_8));
            return new String(cipher.doFinal(payload, 12, payload.length - 12), StandardCharsets.UTF_8);
        } catch (ApiError e) {
            throw e;
        } catch (Exception e) {
            throw ApiError.internal("支付配置无法读取，请联系管理员");
        }
    }

    /** 从请求头提取来源地址，仅用于审计，不参与入账判定。 */
    public static String clientIp(String xForwardedFor, String remoteAddr) {
        String forwarded = xForwardedFor == null ? "" : xForwardedFor.split(",")[0].trim();
        if (!forwarded.isEmpty() && forwarded.length() <= 64) {
            return forwarded;
        }
        return remoteAddr == null || remoteAddr.isBlank() ? "-" : remoteAddr;
    }
}
