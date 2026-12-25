package com.rabbitc.ims.server.controller;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.core.service.AiPortalAuthService;
import com.rabbitc.ims.core.service.PaymentService;
import com.rabbitc.ims.security.PermissionSnapshot;
import com.rabbitc.ims.server.config.AppConfig;
import com.rabbitc.ims.server.middleware.AuthInterceptor;
import jakarta.annotation.PostConstruct;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 缴费与订单接口：管理端配置与订单查询、用户侧下单与收银台、外部支付通知。
 *
 * <p>订单归属来自当前登录身份，金额由服务端按收费项目计算，客户端提交的金额与归属一律忽略；
 * 模拟收银台凭一次性凭证访问，无需登录，支付完成或失败后自动跳回原页面。
 */
@RestController
public class PaymentController {

    /** 支付核心服务。 */
    private final PaymentService payment;
    /** 用户侧身份核验服务。 */
    private final AiPortalAuthService portalAuth;
    /** 全局运行配置。 */
    private final AppConfig config;

    /**
     * 构造支付控制器。
     *
     * @param payment 支付核心服务
     * @param portalAuth 用户侧身份核验服务
     * @param config 全局运行配置
     */
    public PaymentController(PaymentService payment, AiPortalAuthService portalAuth, AppConfig config) {
        this.payment = payment;
        this.portalAuth = portalAuth;
        this.config = config;
    }

    /** 下发部署通道缺省值与部署密钥，密钥不进入日志与响应。 */
    @PostConstruct
    public void init() {
        payment.configure(config.payment().mode(), config.payment().mockBaseUrl(), config.auth().secret());
    }

    // ---- 管理端配置与订单 ----

    /**
     * GET /api/admin/payment-settings：读取脱敏后的支付通道配置。
     *
     * @param request 当前请求
     * @return 通道配置与预置收费项目
     */
    @GetMapping("/api/admin/payment-settings")
    public Map<String, Object> getSettings(HttpServletRequest request) {
        requireAdmin(AuthInterceptor.current(request));
        return payment.getSettings();
    }

    /**
     * PUT /api/admin/payment-settings：保存通道模式与加密凭据。
     *
     * @param request 当前请求
     * @param body 待保存的配置
     * @return 保存后的脱敏配置
     */
    @PutMapping("/api/admin/payment-settings")
    public Map<String, Object> saveSettings(HttpServletRequest request,
                                            @RequestBody(required = false) Map<String, Object> body) {
        return payment.saveSettings(AuthInterceptor.current(request),
                body == null ? Map.of() : body, clientIp(request));
    }

    /**
     * GET /api/admin/pay/orders：分页查看全部支付订单。
     *
     * @param request 当前请求
     * @param page 页码，从 1 开始
     * @param size 每页条数
     * @param status 可选订单状态筛选
     * @return 分页订单列表
     */
    @GetMapping("/api/admin/pay/orders")
    public Map<String, Object> adminOrders(HttpServletRequest request,
                                           @RequestParam(defaultValue = "1") long page,
                                           @RequestParam(defaultValue = "20") long size,
                                           @RequestParam(required = false) String status) {
        requireAdmin(AuthInterceptor.current(request));
        return payment.listAdminOrders(Math.max(1, page), Math.min(200, Math.max(1, size)), status);
    }

    // ---- 用户侧收费项目与订单 ----

    /**
     * GET /api/student/pay/products 与 GET /api/teacher/pay/products：列出当前启用的收费项目。
     *
     * @param request 当前请求
     * @return 收费项目列表与当前通道模式
     */
    @GetMapping({"/api/student/pay/products", "/api/teacher/pay/products"})
    public Map<String, Object> products(HttpServletRequest request) {
        String portal = portalOf(request);
        return payment.products(portal);
    }

    /**
     * GET /api/student/pay/orders 与 GET /api/teacher/pay/orders：分页查看本人订单。
     *
     * @param request 当前请求
     * @param page 页码，从 1 开始
     * @param size 每页条数
     * @return 本人订单分页结果
     */
    @GetMapping({"/api/student/pay/orders", "/api/teacher/pay/orders"})
    public Map<String, Object> listOrders(HttpServletRequest request,
                                          @RequestParam(defaultValue = "1") long page,
                                          @RequestParam(defaultValue = "20") long size) {
        String portal = portalOf(request);
        return payment.listOrders(portal, portalIdentity(request, portal),
                Math.max(1, page), Math.min(200, Math.max(1, size)), request.getHeader(HttpHeaders.HOST));
    }

    /**
     * POST /api/student/pay/orders 与 POST /api/teacher/pay/orders：按收费项目创建订单。
     *
     * @param request 当前请求
     * @param body 收费项目编码与可选业务关联编号
     * @return 新建订单信息
     */
    @PostMapping({"/api/student/pay/orders", "/api/teacher/pay/orders"})
    public Map<String, Object> createOrder(HttpServletRequest request,
                                           @RequestBody(required = false) Map<String, Object> body) {
        String portal = portalOf(request);
        Map<String, Object> safe = body == null ? Map.of() : body;
        return payment.createOrder(portal, portalIdentity(request, portal),
                PaymentService.str(safe.get("productCode")), PaymentService.str(safe.get("bizRefId")));
    }

    /**
     * GET /api/student/pay/orders/{id}/status 与教师端同路径：查看本人订单状态与收银台信息。
     *
     * @param request 当前请求
     * @param id 订单编号
     * @return 订单状态
     */
    @GetMapping({"/api/student/pay/orders/{id}/status", "/api/teacher/pay/orders/{id}/status"})
    public Map<String, Object> orderStatus(HttpServletRequest request, @PathVariable("id") String id) {
        String portal = portalOf(request);
        return payment.orderStatus(portal, portalIdentity(request, portal),
                id, request.getHeader(HttpHeaders.HOST));
    }

    /**
     * POST /api/student/pay/orders/{id}/cancel 与教师端同路径：取消本人未支付订单。
     *
     * @param request 当前请求
     * @param id 订单编号
     * @return 取消结果
     */
    @PostMapping({"/api/student/pay/orders/{id}/cancel", "/api/teacher/pay/orders/{id}/cancel"})
    public Map<String, Object> cancelOrder(HttpServletRequest request, @PathVariable("id") String id) {
        String portal = portalOf(request);
        return payment.cancelOrder(portal, portalIdentity(request, portal), id, clientIp(request));
    }

    /**
     * GET /api/student/pay/orders/{id}/qrcode 与教师端同路径：生成手机可扫描的收银台二维码。
     *
     * @param request 当前请求
     * @param id 订单编号
     * @return 二维码矢量图响应
     */
    @GetMapping({"/api/student/pay/orders/{id}/qrcode", "/api/teacher/pay/orders/{id}/qrcode"})
    public ResponseEntity<String> qrCode(HttpServletRequest request, @PathVariable("id") String id) {
        String portal = portalOf(request);
        String svg = payment.qrCodeSvg(portal, portalIdentity(request, portal),
                id, request.getHeader(HttpHeaders.HOST));
        return withHeaders(svg, PaymentService.qrCodeHeaders());
    }

    // ---- 模拟收银台与实际支付通知 ----

    /**
     * GET /pay/mock/{token}：手机端模拟收银台页面，凭一次性凭证访问，无需登录。
     *
     * @param token 一次性凭证
     * @param result 可选支付结果标记
     * @return 收银台页面
     */
    @GetMapping(value = "/pay/mock/{token}", produces = "text/html;charset=UTF-8")
    public ResponseEntity<String> mockPage(@PathVariable("token") String token,
                                           @RequestParam(required = false) String result) {
        Map<String, Object> info = payment.mockPageInfo(token);
        return withHeaders(PaymentService.renderMockPage(info, result), PaymentService.mockPageHeaders());
    }

    /**
     * POST /api/pay/mock/{token}/complete：手机端点击支付完成，服务端校验后入账。
     *
     * @param token 一次性凭证
     * @param request 当前请求
     * @return 支付结果
     */
    @PostMapping("/api/pay/mock/{token}/complete")
    public Map<String, Object> completeMock(@PathVariable("token") String token,
                                            HttpServletRequest request) {
        return payment.completeMock(token, clientIp(request));
    }

    /**
     * POST /api/pay/mock/{token}/fail：手机端模拟支付失败，记录失败状态并返回原页面。
     *
     * @param token 一次性凭证
     * @param request 当前请求
     * @return 失败处理结果
     */
    @PostMapping("/api/pay/mock/{token}/fail")
    public Map<String, Object> failMock(@PathVariable("token") String token,
                                        HttpServletRequest request) {
        return payment.failMock(token, clientIp(request));
    }

    /**
     * POST /api/pay/wechat/notify：微信支付异步通知，无需登录，按签名与内容校验。
     *
     * @param request 当前请求
     * @param body 通知正文
     * @return 通知校验结果
     */
    @PostMapping(value = "/api/pay/wechat/notify", consumes = MediaType.ALL_VALUE)
    public Map<String, Object> wechatNotify(HttpServletRequest request, @RequestBody(required = false) byte[] body) {
        return payment.verifyWechatNotify(headersOf(request), body == null ? new byte[0] : body);
    }

    /**
     * POST /api/pay/alipay/notify：支付宝异步通知，无需登录，按签名与内容校验。
     *
     * @param request 当前请求
     * @param body 通知正文
     * @return 通知校验结果
     */
    @PostMapping(value = "/api/pay/alipay/notify", consumes = MediaType.ALL_VALUE)
    public Map<String, Object> alipayNotify(HttpServletRequest request, @RequestBody(required = false) byte[] body) {
        return payment.verifyAlipayNotify(headersOf(request), body == null ? new byte[0] : body);
    }

    // ---- 辅助方法 ----

    /** 校验管理端管理员等级。 */
    private static void requireAdmin(PermissionSnapshot user) {
        if (user == null || !user.isAdminLevel()) {
            throw ApiError.forbidden("没有查看支付管理的权限");
        }
    }

    /** 按请求路径判断当前用户侧入口编号。 */
    private static String portalOf(HttpServletRequest request) {
        String uri = request.getRequestURI();
        return uri.startsWith("/api/teacher/") ? AiPortalAuthService.PORTAL_TEACHER
                : AiPortalAuthService.PORTAL_STUDENT;
    }

    /** 从请求头重建当前用户侧身份，确保与拦截器认证结果一致。 */
    private AiPortalAuthService.PortalIdentity portalIdentity(HttpServletRequest request, String portal) {
        AuthInterceptor.currentPortal(request);
        return portalAuth.authenticate(request.getHeader(HttpHeaders.AUTHORIZATION), portal);
    }

    /** 读取来源地址，仅用于审计。 */
    private static String clientIp(HttpServletRequest request) {
        return PaymentService.clientIp(request.getHeader("X-Forwarded-For"), request.getRemoteAddr());
    }

    /** 收集请求头，仅用于支付通知验签。 */
    private static Map<String, String> headersOf(HttpServletRequest request) {
        Map<String, String> out = new LinkedHashMap<>();
        var names = request.getHeaderNames();
        while (names.hasMoreElements()) {
            String name = names.nextElement();
            String value = request.getHeader(name);
            if (name != null && value != null) {
                out.put(name.toLowerCase(java.util.Locale.ROOT), value);
            }
        }
        return out;
    }

    /** 附加安全响应头。 */
    private static ResponseEntity<String> withHeaders(String content, Map<String, String> headers) {
        org.springframework.http.HttpHeaders httpHeaders = new org.springframework.http.HttpHeaders();
        headers.forEach(httpHeaders::set);
        return new ResponseEntity<>(content, httpHeaders, org.springframework.http.HttpStatus.OK);
    }
}
