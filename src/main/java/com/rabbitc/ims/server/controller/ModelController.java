package com.rabbitc.ims.server.controller;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.core.model.PageResult;
import com.rabbitc.ims.core.service.CrudService;
import com.rabbitc.ims.server.middleware.AuthInterceptor;
import com.rabbitc.ims.security.PermissionSnapshot;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 通用模型接口：分页、单条读写、批量删除，路径与现网完全一致。
 *
 * <p>模型可见性、字段权限、行级数据范围与写事务由 {@link CrudService} 统一编排；
 * 内部专用表不进入本路由，返回业务 404。
 */
@RestController
@RequestMapping("/api/models")
public class ModelController {

    /** 通用 CRUD 服务。 */
    private final CrudService crud;

    /**
     * 构造通用模型控制器。
     *
     * @param crud 通用 CRUD 服务
     */
    public ModelController(CrudService crud) {
        this.crud = crud;
    }

    /**
     * GET /api/models/{key}：按查询参数分页读取模型记录。
     *
     * @param request 当前请求
     * @param key 模型 key
     * @param params 查询参数
     * @return 分页结果
     */
    @GetMapping("/{key}")
    public PageResult page(HttpServletRequest request, @PathVariable("key") String key,
                           @RequestParam Map<String, String> params) {
        return crud.page(AuthInterceptor.current(request), key, params);
    }

    /**
     * GET /api/models/{key}/{id}：读取单条模型记录。
     *
     * @param request 当前请求
     * @param key 模型 key
     * @param id 主键文本
     * @return 业务字段名 → 值
     */
    @GetMapping("/{key}/{id}")
    public Map<String, Object> get(HttpServletRequest request, @PathVariable("key") String key,
                                   @PathVariable("id") String id) {
        return crud.get(AuthInterceptor.current(request), key, id);
    }

    /**
     * POST /api/models/{key}：创建模型记录。
     *
     * @param request 当前请求
     * @param key 模型 key
     * @param body 请求体
     * @return 新增后的记录
     */
    @PostMapping("/{key}")
    public Map<String, Object> create(HttpServletRequest request, @PathVariable("key") String key,
                                      @RequestBody(required = false) Map<String, Object> body) {
        return crud.create(AuthInterceptor.current(request), key, body);
    }

    /**
     * PUT /api/models/{key}/{id}：更新模型记录。
     *
     * @param request 当前请求
     * @param key 模型 key
     * @param id 主键文本
     * @param body 请求体
     * @return 更新后的记录
     */
    @PutMapping("/{key}/{id}")
    public Map<String, Object> update(HttpServletRequest request, @PathVariable("key") String key,
                                      @PathVariable("id") String id,
                                      @RequestBody(required = false) Map<String, Object> body) {
        return crud.update(AuthInterceptor.current(request), key, id, body);
    }

    /**
     * DELETE /api/models/{key}/{id}：删除单条模型记录。
     *
     * @param request 当前请求
     * @param key 模型 key
     * @param id 主键文本
     * @return 确认标记
     */
    @DeleteMapping("/{key}/{id}")
    public Map<String, Object> delete(HttpServletRequest request, @PathVariable("key") String key,
                                      @PathVariable("id") String id) {
        crud.delete(AuthInterceptor.current(request), key, id);
        return Map.of("ok", true);
    }

    /**
     * POST /api/models/{key}/batch-delete：按 ids 数组批量删除记录。
     *
     * @param request 当前请求
     * @param key 模型 key
     * @param body 请求体，含 ids 字符串数组
     * @return 实际删除条数
     */
    @PostMapping("/{key}/batch-delete")
    public Map<String, Object> batchDelete(HttpServletRequest request, @PathVariable("key") String key,
                                           @RequestBody(required = false) Map<String, Object> body) {
        List<String> ids = new ArrayList<>();
        if (body != null && body.get("ids") instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String s) {
                    ids.add(s);
                }
            }
        }
        int deleted = crud.deleteBatch(AuthInterceptor.current(request), key, ids);
        return Map.of("deleted", deleted);
    }
}
