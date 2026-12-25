package com.rabbitc.ims.server.config;

import com.moandjiezana.toml.Toml;
import org.springframework.stereotype.Service;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 多语言字符串目录服务：把语言包扁平化为 {@code project.name} 形式的键值表下发前端。
 *
 * <p>语言包缺失或损坏时回退到默认语言包，保证页面不因配置异常而中断。
 * 仅读取语言目录文件，不读取任何业务凭据。
 */
@Service
public class I18nService {

    /** 全局配置。 */
    private final AppConfig config;

    /**
     * 构造字符串目录服务。
     *
     * @param config 全局配置
     */
    public I18nService(AppConfig config) {
        this.config = config;
    }

    /** 返回当前可用语言标识列表。 */
    public List<String> locales() {
        List<String> result = new ArrayList<>();
        Path dir = dir();
        if (Files.isDirectory(dir)) {
            try (var stream = Files.list(dir)) {
                stream.filter(p -> p.toString().endsWith(".toml"))
                        .map(p -> p.getFileName().toString().replaceFirst("\\.toml$", ""))
                        .sorted().forEach(result::add);
            } catch (java.io.IOException ignored) {
                // 目录不可读时返回默认语言，避免影响登录与页面加载。
            }
        }
        if (result.isEmpty()) {
            result.add(defaultLocale());
        }
        return result;
    }

    /**
     * 按请求语言参数返回扁平字符串表；未知语言按兜底语言处理。
     *
     * @param requested 请求语言标识，可为 null
     * @return 键 → 文案
     */
    public Map<String, String> strings(String requested) {
        String locale = normalize(requested);
        if (locale != null) {
            Map<String, String> found = load(locale);
            if (!found.isEmpty()) {
                return found;
            }
        }
        Map<String, String> fallback = load(config.i18n().fallback());
        if (!fallback.isEmpty()) {
            return fallback;
        }
        return load(defaultLocale());
    }

    /** 返回默认语言标识。 */
    public String defaultLocale() {
        String locale = config.i18n().defaultLocale();
        return locale == null || locale.isBlank() ? "zh_cn" : locale;
    }

    /** 返回配置的浏览器持久化开关。 */
    public boolean browserPersist() {
        return config.i18n().browserPersist();
    }

    /** 解析语言包目录，可用 IMS_I18N_DIR 覆盖。 */
    private Path dir() {
        String env = System.getenv("IMS_I18N_DIR");
        String raw = env != null && !env.isBlank() ? env : config.i18n().dir();
        return Path.of(raw == null || raw.isBlank() ? "i18n" : raw).toAbsolutePath().normalize();
    }

    /** 规范化请求语言标识，兼容 zh-CN 与 zh_cn 两种写法。 */
    private String normalize(String requested) {
        if (requested == null || requested.isBlank()) {
            return defaultLocale();
        }
        String clean = requested.trim().replace('-', '_').toLowerCase(Locale.ROOT);
        return clean.matches("[a-z0-9_]{2,32}") ? clean : null;
    }

    /** 读取并扁平化单个语言包。 */
    private Map<String, String> load(String locale) {
        File file = dir().resolve(locale + ".toml").toFile();
        if (!file.isFile()) {
            return Map.of();
        }
        try {
            Toml toml = new Toml().read(file);
            Map<String, String> flat = new LinkedHashMap<>();
            flatten("", toml.toMap(), flat);
            return flat;
        } catch (RuntimeException e) {
            return Map.of();
        }
    }

    /** 递归展开嵌套表，键名以点号连接。 */
    private static void flatten(String prefix, Map<?, ?> source, Map<String, String> target) {
        for (Map.Entry<?, ?> entry : source.entrySet()) {
            String key = entry.getKey().toString();
            String full = prefix.isEmpty() ? key : prefix + "." + key;
            Object value = entry.getValue();
            if (value instanceof Map<?, ?> nested) {
                flatten(full, nested, target);
            } else if (value != null) {
                target.put(full, String.valueOf(value));
            }
        }
    }
}
