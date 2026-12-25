package com.rabbitc.ims.server.controller;

import com.rabbitc.ims.infra.Cache;
import com.rabbitc.ims.infra.InfraHealth;
import com.rabbitc.ims.infra.MessageBus;
import com.rabbitc.ims.server.config.AppConfig;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 运行支撑状态接口：向管理端展示缓存、异步事件通道、数据库模式与关键功能开关。
 *
 * <p>仅只读探测健康状态，响应中不包含连接串、密钥、验证码或口令。
 */
@RestController
@RequestMapping("/api/admin")
public class InfraController {

    /** 业务缓存。 */
    private final Cache cache;
    /** 异步事件总线。 */
    private final MessageBus bus;
    /** 全局配置。 */
    private final AppConfig config;

    /**
     * 构造运行支撑状态控制器。
     *
     * @param cache 业务缓存
     * @param bus 异步事件总线
     * @param config 全局配置
     */
    public InfraController(Cache cache, MessageBus bus, AppConfig config) {
        this.cache = cache;
        this.bus = bus;
        this.config = config;
    }

    /**
     * 将缓存后端名称转换为面向用户的中文说明。
     *
     * @param backend 后端标识
     * @return 中文说明
     */
    private static String cacheLabel(String backend) {
        return "redis".equalsIgnoreCase(backend) ? "高速缓存" : "本地缓存";
    }

    /**
     * 将消息通道名称转换为面向用户的中文说明。
     *
     * @param backend 后端标识
     * @return 中文说明
     */
    private static String busLabel(String backend) {
        return "rabbitmq".equalsIgnoreCase(backend) ? "消息队列" : "本地消息";
    }

    /**
     * 组装单个组件的状态字段。
     *
     * @param enabled 是否在配置中启用
     * @param health 后端健康状态
     * @param label 中文后端名称
     * @return 组件状态映射
     */
    private static Map<String, Object> component(boolean enabled, InfraHealth health, String label) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", enabled);
        out.put("backend", label);
        out.put("ready", health.ready());
        out.put("detail", health.ready() ? "运行正常" : "连接异常，请检查服务配置");
        return out;
    }

    /** GET /api/admin/infra/status：查询缓存、消息总线、数据库方言与关键开关状态。 */
    @GetMapping("/infra/status")
    public Map<String, Object> status() {
        // ---- 段落：只读探测缓存与消息通道 ----
        InfraHealth cacheHealth = cache.health();
        InfraHealth busHealth = bus.health();
        // ---- 段落：汇总数据库方言、页面模板与功能开关 ----
        AppConfig.Dialect dialect = config.detectDialectFromUrl();
        String dialectName = dialect == null
                ? config.dialect().toLowerCase(Locale.ROOT)
                : dialect.name().toLowerCase(Locale.ROOT);
        boolean vueAvailable = Files.isRegularFile(Path.of(config.server().staticDir(), "index.html"));

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("cache", component(config.cache().enabled(), cacheHealth, cacheLabel(cacheHealth.backend())));
        body.put("bus", component(config.rabbitmq().enabled(), busHealth, busLabel(busHealth.backend())));

        Map<String, Object> database = new LinkedHashMap<>();
        database.put("dialect", dialectName);
        database.put("mode", "postgres".equals(dialectName) ? "标准运行" : "兼容模式（构建就绪）");
        body.put("database", database);

        Map<String, Object> vueShell = new LinkedHashMap<>();
        vueShell.put("enabled", config.server().vueShellEnabled());
        vueShell.put("available", vueAvailable);
        body.put("vueShell", vueShell);

        Map<String, Object> flags = new LinkedHashMap<>();
        flags.put("mockVerify", config.auth().mockVerify());
        flags.put("paymentMode", config.payment().mode().toUpperCase(Locale.ROOT));
        flags.put("smsEnabled", config.features().smsEnabled());
        flags.put("auditEnabled", config.features().auditEnabled());
        flags.put("aiAvailable", config.ai().available());
        body.put("config", flags);
        return body;
    }
}
