package com.rabbitc.ims.db.query;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.ModelMeta;
import java.util.Collection;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentSkipListMap;

/**
 * 模型注册表：按 key 索引元数据，驱动建表、菜单与通用 CRUD 接口。
 * 与 Rust 侧 {@code ims_core::registry::ModelRegistry} 口径一致：
 * 区分「通用接口暴露模型」与「内部/专用表」，后者仅能通过 {@link #requireInternal(String)} 获取。
 */
public final class ModelRegistry {

    /** 不暴露为通用 CRUD 入口的模型：关联表、私有配置与大字段统一走专门接口。 */
    public static final List<String> NOT_EXPOSED = List.of(
        "userRole", "rolePermission", "viewConfig", "sysFile", "sysSetting",
        "businessEvent", "aiModel", "recordAttachment"
    );

    /** 按 key 有序保存全部模型元数据，保证菜单与接口输出稳定。 */
    private final ConcurrentSkipListMap<String, ModelMeta> all = new ConcurrentSkipListMap<>();
    /** 不进入通用 CRUD 入口的模型 key 集合。 */
    private final ConcurrentHashMap.KeySetView<String, Boolean> excluded = ConcurrentHashMap.newKeySet();

    /** 构造空注册表，默认使用标准内部表排除集合。 */
    public ModelRegistry() {
        excluded.addAll(NOT_EXPOSED);
    }

    /**
     * 以给定元数据集合构造注册表。
     *
     * @param metas        模型元数据集合
     * @param aiAvailable  部署环境是否提供智能助手能力，为假时隐藏助手配置模型
     */
    public ModelRegistry(Collection<ModelMeta> metas, boolean aiAvailable) {
        this();
        if (metas != null) {
            for (ModelMeta meta : metas) {
                register(meta);
            }
        }
        if (!aiAvailable) {
            excluded.add("aiMcpServer");
            excluded.add("aiSkill");
        }
    }

    /** 以给定元数据集合构造注册表，默认智能助手能力可用。 */
    public ModelRegistry(Collection<ModelMeta> metas) {
        this(metas, true);
    }

    /**
     * 按 key 注册模型元数据，并依据表名前缀自动排除专用表。
     *
     * @param meta 模型元数据，不可为 null
     */
    public void register(ModelMeta meta) {
        if (meta == null || meta.key == null) {
            throw ApiError.badRequest("模型元数据不能为空");
        }
        all.put(meta.key, meta);
        String table = meta.table == null ? "" : meta.table;
        if (table.startsWith("dis_") || table.startsWith("pay_")
            || table.equals("sys_portal") || table.equals("sys_portal_user")) {
            excluded.add(meta.key);
        }
    }

    /**
     * 手动将某个模型排除出通用 CRUD 入口。
     *
     * @param key 模型 key
     */
    public void exclude(String key) {
        if (key != null) {
            excluded.add(key);
        }
    }

    /** 返回全部模型元数据（含内部表），按 key 排序，供启动建表使用。 */
    public List<ModelMeta> all() {
        return List.copyOf(all.values());
    }

    /** 返回可经通用接口访问的模型 key，按字典序排列。 */
    public List<String> exposedKeys() {
        return all.keySet().stream().filter(key -> !excluded.contains(key)).toList();
    }

    /** 按 key 取任意模型元数据（含内部表），不存在时返回 null。 */
    public ModelMeta get(String key) {
        return key == null ? null : all.get(key);
    }

    /**
     * 按 key 取通用接口暴露的模型元数据。
     *
     * @param key 模型 key
     * @return 模型元数据
     * @throws ApiError 未知模型或未暴露时抛出 404
     */
    public ModelMeta require(String key) {
        ModelMeta meta = get(key);
        if (meta == null || excluded.contains(key)) {
            throw ApiError.notFound("未知模型：" + key);
        }
        return meta;
    }

    /**
     * 按 key 取内部模型元数据，不校验通用 CRUD 暴露集合。
     *
     * @param key 模型 key
     * @return 模型元数据
     * @throws ApiError 模型不存在时抛出 404
     */
    public ModelMeta requireInternal(String key) {
        ModelMeta meta = get(key);
        if (meta == null) {
            throw ApiError.notFound("未知模型：" + key);
        }
        return meta;
    }

    /** 按表名前缀推导菜单分组，新增模型无需改配置。 */
    public static String groupOf(ModelMeta meta) {
        return ModelMeta.groupOf(meta == null ? null : meta.table);
    }
}
