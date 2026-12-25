package com.rabbitc.ims.core.model;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;

/** 业务枚举显示选项表：常量名即落库值，标签即前端下拉框显示文本，与历史系统保持一致。 */
public final class EnumOptions {

    /** 枚举名 →（常量名 → 中文标签）的只读映射。 */
    private static final Map<String, Map<String, String>> OPTIONS = new LinkedHashMap<>();

    /** 工具类不允许实例化。 */
    private EnumOptions() {}

    /** 注册 AssetCategory 选项。 */
    private static Map<String, String> AssetCategory() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("DEVICE", "电子设备");
        m.put("FURNITURE", "办公家具");
        m.put("SOFTWARE", "软件许可");
        m.put("VEHICLE", "车辆");
        m.put("OTHER", "其它");
        return Collections.unmodifiableMap(m);
    }

    /** 注册 AssetStatus 选项。 */
    private static Map<String, String> AssetStatus() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("IDLE", "闲置");
        m.put("IN_USE", "使用中");
        m.put("REPAIR", "维修中");
        m.put("SCRAPPED", "已报废");
        return Collections.unmodifiableMap(m);
    }

    /** 注册 DataScope 选项。 */
    private static Map<String, String> DataScope() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("ALL", "全部数据");
        m.put("DEPT", "本部门");
        m.put("SELF", "仅本人");
        return Collections.unmodifiableMap(m);
    }

    /** 注册 RecordStatus 选项。 */
    private static Map<String, String> RecordStatus() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("ENABLED", "启用");
        m.put("DISABLED", "停用");
        return Collections.unmodifiableMap(m);
    }

    /** 注册 TicketPriority 选项。 */
    private static Map<String, String> TicketPriority() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("LOW", "低");
        m.put("NORMAL", "普通");
        m.put("HIGH", "高");
        m.put("URGENT", "紧急");
        return Collections.unmodifiableMap(m);
    }

    /** 注册 TicketStatus 选项。 */
    private static Map<String, String> TicketStatus() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("OPEN", "待处理");
        m.put("PROCESSING", "处理中");
        m.put("RESOLVED", "已解决");
        m.put("CLOSED", "已关闭");
        return Collections.unmodifiableMap(m);
    }

    /** 注册 TicketType 选项。 */
    private static Map<String, String> TicketType() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("INCIDENT", "故障");
        m.put("REQUEST", "服务请求");
        m.put("CHANGE", "变更");
        return Collections.unmodifiableMap(m);
    }

    /** 注册 ToolAccess 选项。 */
    private static Map<String, String> ToolAccess() {
        Map<String, String> m = new LinkedHashMap<>();
        m.put("READ_ONLY", "仅读取");
        m.put("ADD", "可添加");
        m.put("ADD_EDIT", "可添加编辑");
        m.put("FULL", "所有权限");
        return Collections.unmodifiableMap(m);
    }

    /** 静态加载全部枚举选项。 */
    static {
        OPTIONS.put("AssetCategory", AssetCategory());
        OPTIONS.put("AssetStatus", AssetStatus());
        OPTIONS.put("DataScope", DataScope());
        OPTIONS.put("RecordStatus", RecordStatus());
        OPTIONS.put("TicketPriority", TicketPriority());
        OPTIONS.put("TicketStatus", TicketStatus());
        OPTIONS.put("TicketType", TicketType());
        OPTIONS.put("ToolAccess", ToolAccess());
    }

    /** 按枚举名取只读选项表，未知时返回空表。 */
    public static Map<String, String> of(String name) {
        return OPTIONS.getOrDefault(name, Map.of());
    }
}
