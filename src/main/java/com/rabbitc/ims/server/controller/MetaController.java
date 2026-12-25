package com.rabbitc.ims.server.controller;

import com.rabbitc.ims.core.service.MetaService;
import com.rabbitc.ims.server.config.AppConfig;
import com.rabbitc.ims.server.config.I18nService;
import com.rabbitc.ims.server.middleware.AuthInterceptor;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 元数据与公开文案接口：菜单、字段 schema、品牌信息、多语言字符串目录与助手能力开关。
 */
@RestController
@RequestMapping("/api")
public class MetaController {

    /** 元数据服务。 */
    private final MetaService metaService;
    /** 字符串目录服务。 */
    private final I18nService i18n;
    /** 全局配置。 */
    private final AppConfig config;

    /**
     * 构造元数据控制器。
     *
     * @param metaService 元数据服务
     * @param i18n 字符串目录服务
     * @param config 全局配置
     */
    public MetaController(MetaService metaService, I18nService i18n, AppConfig config) {
        this.metaService = metaService;
        this.i18n = i18n;
        this.config = config;
    }

    /** GET /api/nav：仅返回当前用户有查看权限的菜单项。 */
    @GetMapping("/nav")
    public List<Map<String, Object>> nav(HttpServletRequest request) {
        return metaService.nav(AuthInterceptor.current(request));
    }

    /** GET /api/models/{key}/schema：按当前用户权限投影字段 schema。 */
    @GetMapping("/models/{key}/schema")
    public Map<String, Object> schema(HttpServletRequest request, @PathVariable("key") String key) {
        return metaService.schema(AuthInterceptor.current(request), key);
    }

    /** GET /api/strings：下发扁平化字符串目录，未启用多语言时固定返回默认语言包。 */
    @GetMapping("/strings")
    public Map<String, String> strings(
            @RequestParam(value = "locale", required = false) String locale,
            @RequestParam(value = "lang", required = false) String lang) {
        if (!config.i18n().enabled()) {
            return i18n.strings(null);
        }
        return i18n.strings(locale != null && !locale.isBlank() ? locale : lang);
    }

    /** GET /api/i18n/locales：下发多语言开关、默认语言与可用语言列表。 */
    @GetMapping("/i18n/locales")
    public Map<String, Object> locales() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("enabled", config.i18n().enabled());
        out.put("browserPersist", config.i18n().enabled() && i18n.browserPersist());
        out.put("defaultLocale", i18n.defaultLocale());
        out.put("current", i18n.defaultLocale());
        out.put("locales", i18n.locales());
        return out;
    }

    /** GET /api/brand：返回公开站点名称，供页面在登录前展示。 */
    @GetMapping("/brand")
    public Map<String, Object> brand() {
        Map<String, String> catalog = i18n.strings(null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("siteName", catalog.getOrDefault("project.name", "信息管理系统"));
        return out;
    }
}
