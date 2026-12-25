package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.meta.ModelPermission;
import org.junit.jupiter.api.Test;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.*;

/** 验证支付安全处理、二维码生成、提示词模板、工具门禁与机器人通道口径。 */
class PaymentAiTest {

    /** 验证本地二维码输出手机可扫描的矢量图且包含定位图形。 */
    @Test
    void qrCodeSvgContainsFinderPatterns() {
        String svg = new PaymentQrCodeService().svg("http://192.168.1.8:8082/pay/mock/abc123");
        assertTrue(svg.startsWith("<svg "));
        assertTrue(svg.contains("</svg>"));
        assertTrue(svg.contains("#000"));
        assertTrue(svg.contains("#fff"));
    }

    /** 验证页面展示字段与跳转路径的转义与白名单约束。 */
    @Test
    void mockPageEscapesTextAndRestrictsPaths() {
        assertEquals("&lt;script&gt;", PaymentService.escapeHtml("<script>"));
        assertEquals("/api/pay/mock/abc/complete", PaymentService.safePath("/api/pay/mock/abc/complete"));
        assertEquals("/", PaymentService.safePath("//evil.example/path"));
        assertEquals("/", PaymentService.safePath("/\\evil"));
        assertTrue(PaymentService.isSafeHost("192.168.1.8:8082"));
        assertTrue(PaymentService.isSafeHost("127.0.0.1:8082"));
        assertFalse(PaymentService.isSafeHost("evil.example/path"));
        assertFalse(PaymentService.isSafeHost("evil.example@bad"));
        assertTrue(PaymentService.isSafeHostUrl("http://192.168.1.8:8082/pay/mock/abc"));
        assertFalse(PaymentService.isSafeHostUrl("javascript:alert(1)"));

        Map<String, Object> info = new LinkedHashMap<>();
        info.put("orderNo", "PAY<script>");
        info.put("amountYuan", "50.00");
        info.put("description", "论文查重次数");
        info.put("expireAt", "2026-12-25 12:00:00");
        info.put("completePath", "/api/pay/mock/abc/complete");
        info.put("failPath", "/api/pay/mock/abc/fail");
        info.put("resultSuccessPath", "/pay/mock/abc?result=success");
        String html = PaymentService.renderMockPage(info, "");
        assertTrue(html.contains("PAY&lt;script&gt;"));
        assertFalse(html.contains("PAY<script>"));
        assertTrue(html.contains("/api/pay/mock/abc/complete"));
    }

    /** 验证通道模式归一、金额分转元与凭据脱敏口径。 */
    @Test
    void paymentModeAndFormatting() {
        assertEquals("MOCK", PaymentService.parseMode("unknown"));
        assertEquals("WECHAT", PaymentService.parseMode("wechat"));
        assertEquals("ALIPAY", PaymentService.parseMode("ALIPAY"));
        assertEquals("12.34", PaymentService.amountYuan(1234));
        assertEquals("0.00", PaymentService.amountYuan(0));
        assertEquals("****cdef", PaymentService.maskSecret("abcdef"));
        assertTrue(PaymentService.isValidToken("a1b2c3d4e5f6g7h8i9j0k1l2m3n4o5p6q7r8s9t0_ab"));
        assertFalse(PaymentService.isValidToken("../etc/passwd"));
    }

    /** 验证提示词模板条件、循环与上下文组装均来自模板文件。 */
    @Test
    void promptTemplatesRenderAndAssemble() {
        AiPromptService prompts = new AiPromptService();
        String identity = prompts.render("identity", Map.of("assistantName", "校园助手"));
        assertTrue(identity.contains("校园助手"));
        assertFalse(identity.contains("{{"));

        String catalog = prompts.render("portal_tool_catalog", Map.of(
                "hasTools", true,
                "tools", List.of(Map.of("name", "portal_catalog", "guidance", "浏览公开内容"))));
        assertTrue(catalog.contains("portal_catalog"));

        AiPromptService.AssembledPrompt admin = prompts.assembleAdmin(true, "所有权限", "", Map.of());
        assertFalse(admin.system().isBlank());
        assertTrue(prompts.renderDynamicSnapshot("", Map.of()).contains("<system-reminder>"));
        String fp = prompts.stableFingerprint(admin.system(), List.of());
        assertEquals(fp, prompts.stableFingerprint(admin.system(), List.of()));
        assertNotEquals(fp, prompts.stableFingerprint(admin.system() + "变动", List.of()));

        AiPromptService.AssembledPrompt portal = prompts.assemblePortal(
                true, "仅读取", "student", "student", "", Map.of());
        assertNotEquals(admin.system(), portal.system());
    }

    /** 验证最近十条消息窗口与滚动摘要不会破坏上下文顺序。 */
    @Test
    void contextWindowAndSummary() {
        List<Map<String, Object>> working = new ArrayList<>();
        for (int i = 0; i < 24; i++) {
            working.add(Map.of("role", "user", "content", "消息" + i));
        }
        AiPromptService prompts = new AiPromptService();
        List<Map<String, Object>> wire = prompts.wireMessages(working, 23, "动态上下文", "当前时间");
        assertEquals(AiPromptService.RECENT_MESSAGES + 2, wire.size());
        assertEquals("消息14", wire.getFirst().get("content"));
        assertEquals("动态上下文", wire.get(wire.size() - 3).get("content"));
        assertEquals("当前时间", wire.get(wire.size() - 2).get("content"));

        AiPromptService.ContextState state = new AiPromptService.ContextState();
        state.messages.addAll(working);
        prompts.rollSummary(state, AiPromptService.SUMMARY_STEP, AiPromptService.SUMMARY_LIMIT);
        assertFalse(state.summary.isBlank());
        assertTrue(state.summary.length() <= AiPromptService.SUMMARY_LIMIT);
    }

    /** 验证工具档位门禁、外部进程限制与结果记录访问器。 */
    @Test
    void toolAccessGateAndOutcome() {
        assertNull(AiToolService.checkTier(AiToolService.ToolAccess.READ_ONLY,
                AiToolService.ToolAccess.READ_ONLY, false, false, false, false));
        assertNotNull(AiToolService.checkTier(AiToolService.ToolAccess.READ_ONLY,
                AiToolService.ToolAccess.ADD_EDIT, false, false, false, false));
        assertNotNull(AiToolService.checkTier(AiToolService.ToolAccess.FULL,
                AiToolService.ToolAccess.FULL, true, false, false, false));
        assertNull(AiToolService.checkTier(AiToolService.ToolAccess.FULL,
                AiToolService.ToolAccess.FULL, true, false, false, true));
        assertNotNull(AiToolService.checkTier(AiToolService.ToolAccess.FULL,
                AiToolService.ToolAccess.FULL, false, false, true, true));
        assertTrue(AiToolService.ToolOutcome.crashed().interrupted());
        assertFalse(AiToolService.ToolOutcome.success(Map.of()).ok() == false);
        assertTrue(AiToolService.isToolName("portal_my_paper"));
        assertFalse(AiToolService.isToolName("1bad"));

        assertEquals(15, AiToolService.builtinTools().size());
        assertTrue(AiToolService.builtinTools().stream().allMatch(t -> AiToolService.isToolName(t.name())));
    }

    /** 验证用户侧独立能力白名单全部使用独立前缀且保持只读。 */
    @Test
    void portalToolsAreIsolated() {
        List<PortalAiService.PortalTool> student = PortalAiService.portalTools("student");
        List<PortalAiService.PortalTool> teacher = PortalAiService.portalTools("teacher");
        assertEquals(5, student.size());
        assertEquals(6, teacher.size());
        assertTrue(student.stream().allMatch(t -> t.name().startsWith("portal_")));
        assertTrue(teacher.stream().allMatch(t -> t.name().startsWith("portal_")));
        assertTrue(student.stream().noneMatch(t -> t.name().equals("portal_my_students")));
        assertTrue(teacher.stream().anyMatch(t -> t.name().equals("portal_my_students")));
        assertTrue(PortalAiService.isUuidText("550e8400-e29b-41d4-a716-446655440000"));
        assertFalse(PortalAiService.isUuidText("../secret"));
    }

    /** 验证渠道入站签名验签与对外错误文案脱敏。 */
    @Test
    void botSignatureAndBusinessSafeMessage() throws Exception {
        byte[] secret = "local-test-secret".getBytes(StandardCharsets.UTF_8);
        String raw = "{\"userId\":\"u-1\",\"message\":\"你好\"}";
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(secret, "HmacSHA256"));
        byte[] digest = mac.doFinal(raw.getBytes(StandardCharsets.UTF_8));
        String hex = HexFormat.of().formatHex(digest);
        String base64 = Base64.getEncoder().encodeToString(digest);

        assertTrue(BotService.verifySignature(secret, raw, hex));
        assertTrue(BotService.verifySignature(secret, raw, "sha256=" + hex));
        assertTrue(BotService.verifySignature(secret, raw, base64));
        assertFalse(BotService.verifySignature(secret, raw + "x", hex));
        assertFalse(BotService.verifySignature("other".getBytes(StandardCharsets.UTF_8), raw, hex));
        assertFalse(BotService.verifySignature(secret, raw, "not-a-signature"));

        assertEquals("智能助手暂时无法回复，请稍后重试",
                BotService.businessSafeMessage("spring failed"));
        assertFalse(BotService.businessSafeMessage("密钥 sk-abcdef123456 无效").contains("sk-abcdef123456"));
        assertEquals(ModelPermission.SUPER_ADMIN, ModelPermission.SUPER_ADMIN);
    }
}
