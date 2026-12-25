package com.rabbitc.ims.server.controller;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.ModelPermission;
import com.rabbitc.ims.core.model.PageResult;
import com.rabbitc.ims.core.service.CrudService;
import com.rabbitc.ims.core.service.FileAccessService;
import com.rabbitc.ims.core.service.MetaService;
import com.rabbitc.ims.db.query.Query;
import com.rabbitc.ims.security.DataScope;
import com.rabbitc.ims.security.PasswordHash;
import com.rabbitc.ims.security.PermissionSnapshot;
import com.rabbitc.ims.server.config.AppConfig;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 管理端公共小路由：工作台统计与报表、系统图像设置、运行日志、角色权限矩阵与运维策略。
 *
 * <p>仅承载具体业务子路径，不占用三端认证路由；控制器负责提取认证头与来源地址，
 * 所有 SQL 标识符来自 {@link ModelMeta} 白名单，业务值一律参数绑定。
 */
@RestController
public class SystemController {

    /** 运行日志默认读取行数。 */
    private static final int DEFAULT_LOG_LINES = 100;
    /** 运行日志最大读取行数。 */
    private static final int MAX_LOG_LINES = 500;
    /** 关键字最大长度。 */
    private static final int MAX_KEYWORD_LEN = 100;
    /** 清空确认令牌有效期（秒）。 */
    private static final long RESET_TOKEN_TTL = 300;
    /** 清空确认语。 */
    private static final String RESET_CONFIRMATION = "清空所有数据";
    /** 系统图像设置白名单键。 */
    private static final Set<String> BRAND_KEYS = Set.of("siteName", "logoUrl", "loginImageUrl");
    /** 日期时间格式。 */
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 单次统计扫描上限。 */
    private static final int REPORT_LIMIT = 200;

    /** 公共业务支撑服务。 */
    private final FileAccessService access;
    /** 通用增删改查服务。 */
    private final CrudService crud;
    /** 元数据服务。 */
    private final MetaService metaService;
    /** 全局配置。 */
    private final AppConfig config;
    /** 一次性清空确认令牌：令牌 → 用户编号与签发时间。 */
    private final Map<String, ResetTicket> resetTickets = new ConcurrentHashMap<>();

    /**
     * 装配公共小路由控制器。
     *
     * @param access 公共业务支撑服务
     * @param crud 通用增删改查服务
     * @param metaService 元数据服务
     * @param config 全局配置
     */
    public SystemController(FileAccessService access, CrudService crud,
                            MetaService metaService, AppConfig config) {
        this.access = access;
        this.crud = crud;
        this.metaService = metaService;
        this.config = config;
    }

    // ---- 统计与报表 ----

    /** GET /api/stats：查询工作台统计指标。 */
    @GetMapping("/api/stats")
    public Map<String, Object> stats(HttpServletRequest request,
                                     @RequestParam(value = "from", required = false) String from,
                                     @RequestParam(value = "to", required = false) String to,
                                     @RequestParam(value = "department", required = false) String department) {
        // ---- 汇总可见模型卡片 ----
        PermissionSnapshot user = current(request);
        Map<String, Object> out = new LinkedHashMap<>();
        List<Map<String, Object>> cards = new ArrayList<>();
        for (String key : access.registry().exposedKeys()) {
            ModelMeta meta = access.registry().get(key);
            if (meta != null && metaService.canView(user, meta, key)) {
                Map<String, Object> card = new LinkedHashMap<>();
                card.put("key", key);
                card.put("name", meta.name);
                card.put("icon", meta.icon);
                card.put("count", crud.count(user, key));
                cards.add(card);
            }
        }
        out.put("cards", cards);
        // ---- 统计工单状态与逾期情况 ----
        ModelMeta ticketMeta = access.registry().get("ticket");
        if (ticketMeta != null && metaService.canView(user, ticketMeta, "ticket")) {
            List<Map<String, Object>> tickets = reportTickets(user, from, to, department);
            Map<String, Long> counts = new LinkedHashMap<>();
            counts.put("OPEN", 0L);
            counts.put("PROCESSING", 0L);
            counts.put("RESOLVED", 0L);
            counts.put("CLOSED", 0L);
            long overdue = 0;
            LocalDate today = LocalDate.now();
            for (Map<String, Object> ticket : tickets) {
                String status = FileAccessService.text(ticket, "status");
                counts.merge(status, 1L, Long::sum);
                String due = FileAccessService.text(ticket, "dueDate");
                if (("OPEN".equals(status) || "PROCESSING".equals(status)) && !due.isEmpty()) {
                    try {
                        if (LocalDate.parse(due).isBefore(today)) {
                            overdue++;
                        }
                    } catch (Exception ignored) {
                        // 日期格式非法时忽略逾期判定
                    }
                }
            }
            out.put("tickets", counts);
            out.put("ticketTotal", tickets.size());
            out.put("overdueTickets", overdue);
            out.put("ticketDepartments", departments(user));
        }
        // ---- 附加最近审计记录 ----
        out.put("recent", recentAudit(user));
        return out;
    }

    /** GET /api/stats/tickets.csv：导出工单明细 CSV 附件。 */
    @GetMapping("/api/stats/tickets.csv")
    public ResponseEntity<byte[]> ticketsCsv(HttpServletRequest request,
                                             @RequestParam(value = "from", required = false) String from,
                                             @RequestParam(value = "to", required = false) String to,
                                             @RequestParam(value = "department", required = false) String department) {
        PermissionSnapshot user = current(request);
        StringBuilder out = new StringBuilder("\uFEFF工单ID,标题,状态,优先级,部门,处理人,创建时间,截止日期\r\n");
        for (Map<String, Object> ticket : reportTickets(user, from, to, department)) {
            String[] cells = {
                FileAccessService.text(ticket, "id"),
                FileAccessService.text(ticket, "title"),
                FileAccessService.text(ticket, "statusText").isEmpty()
                    ? FileAccessService.text(ticket, "status") : FileAccessService.text(ticket, "statusText"),
                FileAccessService.text(ticket, "priorityText").isEmpty()
                    ? FileAccessService.text(ticket, "priority") : FileAccessService.text(ticket, "priorityText"),
                FileAccessService.text(ticket, "dept"),
                FileAccessService.text(ticket, "assignee"),
                FileAccessService.text(ticket, "createdAt"),
                FileAccessService.text(ticket, "dueDate")
            };
            for (int i = 0; i < cells.length; i++) {
                if (i > 0) {
                    out.append(',');
                }
                out.append(csvCell(cells[i]));
            }
            out.append("\r\n");
        }
        return ResponseEntity.ok()
            .contentType(MediaType.parseMediaType("text/csv; charset=utf-8"))
            .header(HttpHeaders.CONTENT_DISPOSITION, "attachment; filename=ims-tickets.csv")
            .body(out.toString().getBytes(StandardCharsets.UTF_8));
    }

    // ---- 系统图像设置 ----

    /** GET /api/settings：读取系统图像设置。 */
    @GetMapping("/api/settings")
    public Map<String, Object> settings(HttpServletRequest request) {
        requireSettingManage(current(request));
        return brandSettings();
    }

    /** PUT /api/settings：保存系统图像设置。 */
    @PutMapping("/api/settings")
    public Map<String, Object> saveSettings(HttpServletRequest request,
                                            @RequestBody(required = false) Map<String, Object> body) {
        PermissionSnapshot user = current(request);
        requireSettingManage(user);
        if (body == null) {
            throw ApiError.badRequest("提交的内容不符合要求");
        }
        Map<String, String> values = new LinkedHashMap<>();
        for (Map.Entry<String, Object> entry : body.entrySet()) {
            String key = entry.getKey();
            if (!BRAND_KEYS.contains(key)) {
                throw ApiError.badRequest("未知设置项：" + key);
            }
            Object value = entry.getValue();
            if (value != null && !(value instanceof String)) {
                throw ApiError.badRequest("设置值必须是字符串：" + key);
            }
            String text = value == null ? "" : ((String) value).trim();
            if (text.length() > 255) {
                throw ApiError.badRequest("设置值过长，大图请通过文件接口上传后引用链接");
            }
            values.put(key, text);
        }
        ModelMeta meta = access.meta("sysSetting");
        for (Map.Entry<String, String> entry : values.entrySet()) {
            Query query = Query.of(meta).whereEq("settingKey", entry.getKey());
            Map<String, Object> existing = access.first(query);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("settingValue", entry.getValue());
            if (existing == null) {
                row.put("settingKey", entry.getKey());
                access.insert(meta, row);
            } else {
                access.update(meta, FileAccessService.text(existing, "id"), row);
            }
        }
        access.audit(user.uid(), "修改", "系统设置", "", String.join("、", values.keySet()),
            clientIp(request));
        return brandSettings();
    }

    /** POST /api/settings/brand-cache/refresh：重新读取并返回品牌配置。 */
    @PostMapping("/api/settings/brand-cache/refresh")
    public Map<String, Object> refreshBrand(HttpServletRequest request) {
        requireSettingManage(current(request));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", "refreshed");
        out.put("brand", brandSettings());
        return out;
    }

    // ---- 运行日志 ----

    /** GET /api/admin/logs：查询当前服务器运行日志。 */
    @GetMapping("/api/admin/logs")
    public Map<String, Object> logs(HttpServletRequest request,
                                    @RequestParam(value = "level", required = false) String level,
                                    @RequestParam(value = "keyword", required = false) String keyword,
                                    @RequestParam(value = "limit", required = false) Integer limit) {
        // ---- 校验超级管理员权限 ----
        PermissionSnapshot user = current(request);
        if (user.level() < ModelPermission.SUPER_ADMIN) {
            throw ApiError.forbidden("仅超级管理员可查看服务器运行日志");
        }
        // ---- 归一化日志级别与查询参数 ----
        String normalized = level == null ? "" : level.trim().toLowerCase(Locale.ROOT);
        if (!normalized.isEmpty() && !Set.of("trace", "debug", "info", "warn", "error", "all").contains(normalized)) {
            throw ApiError.badRequest("日志级别仅支持全部、追踪、调试、信息、警告或错误");
        }
        String needle = keyword == null ? "" : keyword.trim();
        if (needle.codePointCount(0, needle.length()) > MAX_KEYWORD_LEN) {
            needle = needle.substring(0, Math.min(needle.length(), MAX_KEYWORD_LEN));
        }
        int lines = limit == null ? DEFAULT_LOG_LINES : Math.min(MAX_LOG_LINES, Math.max(1, limit));
        // ---- 逐行读取日志文件并按条件过滤 ----
        String logFile = config.logging() == null ? "" : config.logging().file();
        List<String> matched = new ArrayList<>();
        int total = 0;
        if (logFile != null && !logFile.isBlank()) {
            Path path = Path.of(logFile);
            if (Files.isRegularFile(path)) {
                try (var reader = Files.newBufferedReader(path, StandardCharsets.UTF_8)) {
                    String line;
                    while ((line = reader.readLine()) != null) {
                        if (!normalized.isEmpty() && !"all".equals(normalized)
                            && !line.toLowerCase(Locale.ROOT).contains(normalized)) {
                            continue;
                        }
                        if (!needle.isEmpty() && !line.toLowerCase(Locale.ROOT)
                            .contains(needle.toLowerCase(Locale.ROOT))) {
                            continue;
                        }
                        total++;
                        if (matched.size() < lines) {
                            matched.add(line);
                        }
                    }
                } catch (Exception e) {
                    throw ApiError.internal("读取服务器日志失败，请稍后重试");
                }
            }
        }
        // ---- 汇总匹配结果 ----
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("lines", matched);
        out.put("total", total);
        out.put("file", logFile == null ? "" : logFile);
        return out;
    }

    // ---- 角色与权限矩阵 ----

    /** GET /api/roles：列出角色定义。 */
    @GetMapping("/api/roles")
    public List<Map<String, Object>> roles(HttpServletRequest request) {
        requireAdmin(current(request), "没有查看「角色与权限」的权限");
        Query query = Query.of(access.meta("role")).orderBy("level", true);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : access.rows(query)) {
            Map<String, Object> item = new LinkedHashMap<>();
            for (String key : List.of("id", "code", "name", "level", "dataScope", "builtin", "remark")) {
                item.put(key, row.get(key));
            }
            out.add(item);
        }
        return out;
    }

    /** POST /api/roles：新建角色。 */
    @PostMapping("/api/roles")
    public Map<String, Object> createRole(HttpServletRequest request,
                                          @RequestBody(required = false) Map<String, Object> body) {
        PermissionSnapshot user = requireRoleManage(current(request));
        Map<String, Object> data = requireObject(body);
        String code = FileAccessService.text(data, "code");
        if (code.isEmpty()) {
            throw ApiError.badRequest("角色编码不能为空");
        }
        ModelMeta meta = access.meta("role");
        if (access.first(Query.of(meta).whereEq("code", code)) != null) {
            throw ApiError.badRequest("角色编码已存在");
        }
        long level = Math.min(4, Math.max(0, FileAccessService.longOf(data, "level", 1L)));
        String name = FileAccessService.text(data, "name");
        if (name.isEmpty()) {
            name = code;
        }
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("code", code);
        row.put("name", name);
        row.put("level", level);
        row.put("dataScope", DataScope.parse(FileAccessService.text(data, "dataScope")).asStr());
        row.put("builtin", false);
        row.put("remark", FileAccessService.text(data, "remark"));
        String id = access.insert(meta, row);
        access.audit(user.uid(), "新增", "角色", id, name, clientIp(request));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", id);
        out.put("code", code);
        out.put("name", name);
        return out;
    }

    /** DELETE /api/roles/{id}：删除非内置角色及关联授权。 */
    @DeleteMapping("/api/roles/{id}")
    public Map<String, Object> deleteRole(HttpServletRequest request,
                                          @PathVariable("id") String id) {
        PermissionSnapshot user = requireRoleManage(current(request));
        Map<String, Object> row = access.requireOne(access.meta("role"), id);
        if (FileAccessService.bool(row, "builtin", false)) {
            throw ApiError.badRequest("内置角色不允许删除");
        }
        for (String key : List.of("rolePermission", "userRole")) {
            ModelMeta link = access.registry().get(key);
            if (link != null) {
                for (Map<String, Object> item : access.rows(Query.of(link).whereEq("roleId", id))) {
                    access.delete(link, FileAccessService.text(item, "id"));
                }
            }
        }
        access.delete(access.meta("role"), id);
        access.audit(user.uid(), "删除", "角色", id, FileAccessService.text(row, "name"), clientIp(request));
        return Map.of("ok", true);
    }

    /** GET /api/permissions：列出权限项字典。 */
    @GetMapping("/api/permissions")
    public List<Map<String, Object>> permissions(HttpServletRequest request) {
        requireAdmin(current(request), "没有查看「角色与权限」的权限");
        Query query = Query.of(access.meta("permission"))
            .orderBy("groupName", false).orderBy("sortNo", false);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : access.rows(query)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.get("id"));
            item.put("code", row.get("code"));
            item.put("name", row.get("name"));
            item.put("group", row.get("groupName"));
            item.put("remark", row.get("remark"));
            out.add(item);
        }
        return out;
    }

    /** GET /api/roles/{id}/permissions：读取角色当前绑定的权限编号。 */
    @GetMapping("/api/roles/{id}/permissions")
    public Map<String, Object> rolePermissions(HttpServletRequest request,
                                                @PathVariable("id") String id) {
        requireAdmin(current(request), "没有查看「角色与权限」的权限");
        access.requireOne(access.meta("role"), id);
        List<String> ids = new ArrayList<>();
        for (Map<String, Object> row : access.rows(Query.of(access.meta("rolePermission")).whereEq("roleId", id))) {
            ids.add(FileAccessService.text(row, "permissionId"));
        }
        return Map.of("permissionIds", ids);
    }

    /** PUT /api/roles/{id}/permissions：整体替换角色的权限集合。 */
    @PutMapping("/api/roles/{id}/permissions")
    public Map<String, Object> replacePermissions(HttpServletRequest request,
                                                  @PathVariable("id") String id,
                                                  @RequestBody(required = false) Map<String, Object> body) {
        PermissionSnapshot user = requireRoleManage(current(request));
        access.requireOne(access.meta("role"), id);
        Map<String, Object> data = requireObject(body);
        Set<String> unique = new LinkedHashSet<>();
        if (data.get("permissionIds") instanceof List<?> list) {
            for (Object item : list) {
                String value = FileAccessService.text(item);
                if (!value.isEmpty()) {
                    unique.add(value);
                }
            }
        }
        ModelMeta linkMeta = access.meta("rolePermission");
        for (Map<String, Object> row : access.rows(Query.of(linkMeta).whereEq("roleId", id))) {
            access.delete(linkMeta, FileAccessService.text(row, "id"));
        }
        Set<String> valid = new LinkedHashSet<>();
        for (Map<String, Object> row : access.rows(Query.of(access.meta("permission")).inValues("id", unique))) {
            valid.add(FileAccessService.text(row, "id"));
        }
        for (String pid : valid) {
            Map<String, Object> link = new LinkedHashMap<>();
            link.put("roleId", id);
            link.put("permissionId", pid);
            access.insert(linkMeta, link);
        }
        access.audit(user.uid(), "修改", "角色权限", id, "分配 " + valid.size() + " 个权限点", clientIp(request));
        return Map.of("permissionIds", valid);
    }

    // ---- 运维策略 ----

    /** GET /api/system/log-settings：读取运行日志策略。 */
    @GetMapping("/api/system/log-settings")
    public Map<String, Object> logSettings(HttpServletRequest request) {
        requireSuper(current(request));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("retentionDays", retentionDays());
        out.put("logFile", config.logging() == null || config.logging().file() == null
            ? "" : config.logging().file());
        return out;
    }

    /** PUT /api/system/log-settings：修改运行日志保留天数。 */
    @PutMapping("/api/system/log-settings")
    public Map<String, Object> setLogSettings(HttpServletRequest request,
                                              @RequestBody(required = false) Map<String, Object> body) {
        requireSuper(current(request));
        Map<String, Object> data = requireObject(body);
        long days = FileAccessService.longOf(data, "retentionDays", -1L);
        if (days < 0 || days > 3650) {
            throw ApiError.badRequest("保留天数需在 0 至 3650 之间");
        }
        upsertSetting("logRetentionDays", String.valueOf(days));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("retentionDays", days);
        out.put("logFile", config.logging() == null || config.logging().file() == null
            ? "" : config.logging().file());
        return out;
    }

    /** POST /api/system/data-reset/verify：清空数据前的密码二次确认。 */
    @PostMapping("/api/system/data-reset/verify")
    public Map<String, Object> verifyReset(HttpServletRequest request,
                                           @RequestBody(required = false) Map<String, Object> body) {
        PermissionSnapshot user = requireSuper(current(request));
        Map<String, Object> data = requireObject(body);
        String password = FileAccessService.text(data, "password");
        Map<String, Object> row = access.findOne(access.meta("user"), user.uid());
        if (row == null || !PasswordHash.verify(password, FileAccessService.text(row, "passwordHash"))) {
            throw ApiError.badRequest("密码不正确");
        }
        long now = Instant.now().getEpochSecond();
        resetTickets.entrySet().removeIf(entry -> now - entry.getValue().issuedAt() > RESET_TOKEN_TTL
            || !user.uid().equals(entry.getValue().uid()));
        String token = FileAccessService.uuid();
        resetTickets.put(token, new ResetTicket(user.uid(), now));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("token", token);
        out.put("expiresInSeconds", RESET_TOKEN_TTL);
        return out;
    }

    /** POST /api/system/data-reset/execute：凭一次性令牌与确认词清空业务数据。 */
    @PostMapping("/api/system/data-reset/execute")
    public Map<String, Object> executeReset(HttpServletRequest request,
                                            @RequestBody(required = false) Map<String, Object> body) {
        PermissionSnapshot user = requireSuper(current(request));
        Map<String, Object> data = requireObject(body);
        String token = FileAccessService.text(data, "token");
        String confirmation = FileAccessService.text(data, "confirmation");
        long now = Instant.now().getEpochSecond();
        resetTickets.entrySet().removeIf(entry -> now - entry.getValue().issuedAt() > RESET_TOKEN_TTL);
        ResetTicket ticket = resetTickets.remove(token);
        if (ticket == null || !user.uid().equals(ticket.uid())) {
            throw ApiError.badRequest("确认令牌无效或已过期，请重新验证密码");
        }
        if (!RESET_CONFIRMATION.equals(confirmation)) {
            throw ApiError.badRequest("确认语不正确");
        }
        // ---- 仅清空业务数据表，保留账号、角色与权限体系 ----
        Set<String> keep = Set.of("user", "role", "permission", "rolePermission", "userRole",
            "department", "sysPortal", "sysPortalUser", "sysSetting", "sysFile", "auditLog");
        long deleted = 0;
        for (String key : access.registry().exposedKeys()) {
            if (keep.contains(key)) {
                continue;
            }
            ModelMeta meta = access.registry().get(key);
            if (meta == null) {
                continue;
            }
            for (Map<String, Object> row : access.rows(Query.of(meta))) {
                access.delete(meta, FileAccessService.text(row, meta.idField().name));
                deleted++;
            }
        }
        access.audit(user.uid(), "清空", "系统数据", "", "清空业务数据", clientIp(request));
        return Map.of("deleted", deleted);
    }

    // ---- 内部辅助 ----

    /** 读取当前管理端权限快照。 */
    private PermissionSnapshot current(HttpServletRequest request) {
        return access.requireAdmin(request.getHeader("Authorization"));
    }

    /** 校验管理端权限等级。 */
    private static void requireAdmin(PermissionSnapshot user, String message) {
        if (user.level() < ModelPermission.ADMIN) {
            throw ApiError.forbidden(message);
        }
    }

    /** 校验系统图像设置管理权限。 */
    private static void requireSettingManage(PermissionSnapshot user) {
        if (!user.hasPermission("system:setting:manage")) {
            throw ApiError.forbidden("没有管理系统设置的权限");
        }
    }

    /** 校验角色权限管理权限。 */
    private PermissionSnapshot requireRoleManage(PermissionSnapshot user) {
        if (!user.hasPermission("system:role:manage")) {
            throw ApiError.forbidden("没有管理角色与权限的权限");
        }
        return user;
    }

    /** 校验超级管理员等级。 */
    private static PermissionSnapshot requireSuper(PermissionSnapshot user) {
        if (user.level() < ModelPermission.SUPER_ADMIN) {
            throw ApiError.forbidden("没有执行该运维操作的权限");
        }
        return user;
    }

    /** 读取系统图像设置白名单键值，站点名为空时保留空串。 */
    private Map<String, Object> brandSettings() {
        Map<String, Object> out = new LinkedHashMap<>();
        for (String key : List.of("siteName", "logoUrl", "loginImageUrl")) {
            out.put(key, "");
        }
        for (Map<String, Object> row : access.rows(Query.of(access.meta("sysSetting")))) {
            String key = FileAccessService.text(row, "settingKey");
            if (BRAND_KEYS.contains(key)) {
                out.put(key, FileAccessService.text(row, "settingValue"));
            }
        }
        return out;
    }

    /** 读取运行日志保留天数，未配置时返回 30。 */
    private long retentionDays() {
        for (Map<String, Object> row : access.rows(Query.of(access.meta("sysSetting"))
            .whereEq("settingKey", "logRetentionDays"))) {
            long value = FileAccessService.longOf(row, "settingValue", 30L);
            return Math.max(0, Math.min(3650, value));
        }
        return 30;
    }

    /** 写入或更新系统设置项。 */
    private void upsertSetting(String key, String value) {
        ModelMeta meta = access.meta("sysSetting");
        Map<String, Object> existing = access.first(Query.of(meta).whereEq("settingKey", key));
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("settingValue", value);
        if (existing == null) {
            row.put("settingKey", key);
            access.insert(meta, row);
        } else {
            access.update(meta, FileAccessService.text(existing, "id"), row);
        }
    }

    /** 按当前可见范围读取工单报表行，并施加日期与院系筛选。 */
    private List<Map<String, Object>> reportTickets(PermissionSnapshot user, String from, String to, String dept) {
        Map<String, String> params = new LinkedHashMap<>();
        params.put("size", String.valueOf(REPORT_LIMIT));
        if (dept != null && !dept.isBlank()) {
            params.put("deptId", dept.trim());
        }
        PageResult page = crud.page(user, "ticket", params);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : page.rows()) {
            String created = FileAccessService.text(row, "createdAt");
            if (from != null && !from.isBlank() && created.compareTo(from.trim()) < 0) {
                continue;
            }
            if (to != null && !to.isBlank() && created.compareTo(to.trim() + " 23:59:59") > 0) {
                continue;
            }
            out.add(row);
        }
        return out;
    }

    /** 读取当前用户可见的院系字典。 */
    private Map<String, String> departments(PermissionSnapshot user) {
        Map<String, String> out = new LinkedHashMap<>();
        ModelMeta meta = access.registry().get("department");
        if (meta == null || !metaService.canView(user, meta, "department")) {
            return out;
        }
        for (Map<String, Object> row : access.rows(Query.of(meta))) {
            out.put(FileAccessService.text(row, "id"), FileAccessService.text(row, "name"));
        }
        return out;
    }

    /** 读取最近 6 条审计记录，仅管理员可见。 */
    private List<Map<String, Object>> recentAudit(PermissionSnapshot user) {
        if (user.level() < ModelPermission.ADMIN) {
            return List.of();
        }
        ModelMeta meta = access.registry().get("auditLog");
        if (meta == null) {
            return List.of();
        }
        Query query = Query.of(meta).orderBy("createdAt", true);
        query.limit = 6L;
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : access.rows(query)) {
            String created = FileAccessService.text(row, "createdAt");
            String time = created;
            LocalDateTime parsed = FileAccessService.parseDateTime(created);
            if (parsed != null) {
                time = parsed.format(DateTimeFormatter.ofPattern("MM-dd HH:mm"));
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", row.get("id"));
            item.put("action", row.get("action"));
            item.put("model", row.get("model"));
            item.put("actor", row.get("actorName"));
            item.put("detail", row.get("detail"));
            item.put("time", time);
            out.add(item);
        }
        return out;
    }

    /** CSV 单元格转义，阻止表格软件把文本当公式执行。 */
    private static String csvCell(String value) {
        String trimmed = value == null ? "" : value.stripLeading();
        boolean dangerous = trimmed.startsWith("=") || trimmed.startsWith("+")
            || trimmed.startsWith("-") || trimmed.startsWith("@")
            || value.startsWith("\t") || value.startsWith("\r") || value.startsWith("\n");
        String safe = dangerous ? "'" + value : value;
        return "\"" + safe.replace("\"", "\"\"") + "\"";
    }

    /** 要求请求体为 JSON 对象。 */
    private static Map<String, Object> requireObject(Map<String, Object> body) {
        if (body == null) {
            throw ApiError.badRequest("提交的内容不符合要求");
        }
        return body;
    }

    /** 从请求头提取审计来源地址，不向业务层传递 HTTP 类型。 */
    private static String clientIp(HttpServletRequest request) {
        return FileAccessService.clientIp(request.getHeader("X-Forwarded-For"));
    }

    /** 一次性清空确认凭证。 */
    private record ResetTicket(String uid, long issuedAt) {}
}
