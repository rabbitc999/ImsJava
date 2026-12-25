package com.rabbitc.ims.server.controller;

import com.rabbitc.ims.core.model.PageResult;
import com.rabbitc.ims.core.service.PortalAuthService;
import com.rabbitc.ims.core.service.PortalCrudService;
import com.rabbitc.ims.server.middleware.AuthInterceptor;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 用户侧通用数据接口：教师端与学生端各自挂载，强制按当前账号归属过滤。
 *
 * <p>路径与用户侧接口分区保持一致，身份由认证拦截器按入口写入请求属性，
 * 所有查询条件、写入字段与行级可见性由 {@link PortalCrudService} 统一收敛。
 */
@RestController
public class PortalCrudController {

    /** 用户侧通用数据服务。 */
    private final PortalCrudService crud;

    /**
     * 构造用户侧通用数据控制器。
     *
     * @param crud 用户侧通用数据服务
     */
    public PortalCrudController(PortalCrudService crud) {
        this.crud = crud;
    }

    /**
     * GET /api/teacher/models/{key} 与 GET /api/student/models/{key}：归属内分页查询。
     *
     * @param request 当前请求
     * @param key 模型 key
     * @param params 查询参数
     * @return 分页结果
     */
    @GetMapping({"/api/teacher/models/{key}", "/api/student/models/{key}"})
    public PageResult page(HttpServletRequest request, @PathVariable("key") String key,
                           @RequestParam Map<String, String> params) {
        return crud.page(AuthInterceptor.currentPortal(request), key, params);
    }

    /**
     * GET /api/teacher/models/{key}/{id} 与 GET /api/student/models/{key}/{id}：归属内单条读取。
     *
     * @param request 当前请求
     * @param key 模型 key
     * @param id 主键文本
     * @return 业务字段名 → 值
     */
    @GetMapping({"/api/teacher/models/{key}/{id}", "/api/student/models/{key}/{id}"})
    public Map<String, Object> get(HttpServletRequest request, @PathVariable("key") String key,
                                   @PathVariable("id") String id) {
        return crud.get(AuthInterceptor.currentPortal(request), key, id);
    }

    /**
     * POST /api/teacher/models/{key} 与 POST /api/student/models/{key}：创建归属内记录。
     *
     * @param request 当前请求
     * @param key 模型 key
     * @param body 请求体
     * @return 新增后的记录
     */
    @PostMapping({"/api/teacher/models/{key}", "/api/student/models/{key}"})
    public Map<String, Object> create(HttpServletRequest request, @PathVariable("key") String key,
                                      @RequestBody(required = false) Map<String, Object> body) {
        return crud.create(AuthInterceptor.currentPortal(request), key, body);
    }

    /**
     * PUT /api/teacher/models/{key}/{id} 与 PUT /api/student/models/{key}/{id}：更新归属内记录。
     *
     * @param request 当前请求
     * @param key 模型 key
     * @param id 主键文本
     * @param body 待更新字段
     * @return 更新后的记录
     */
    @PutMapping({"/api/teacher/models/{key}/{id}", "/api/student/models/{key}/{id}"})
    public Map<String, Object> update(HttpServletRequest request, @PathVariable("key") String key,
                                      @PathVariable("id") String id,
                                      @RequestBody(required = false) Map<String, Object> body) {
        return crud.update(AuthInterceptor.currentPortal(request), key, id, body);
    }

    /**
     * DELETE /api/teacher/models/{key}/{id} 与 DELETE /api/student/models/{key}/{id}：删除归属内记录。
     *
     * @param request 当前请求
     * @param key 模型 key
     * @param id 主键文本
     * @return 确认标记
     */
    @DeleteMapping({"/api/teacher/models/{key}/{id}", "/api/student/models/{key}/{id}"})
    public Map<String, Object> delete(HttpServletRequest request, @PathVariable("key") String key,
                                      @PathVariable("id") String id) {
        crud.delete(AuthInterceptor.currentPortal(request), key, id);
        return Map.of("ok", true);
    }

    /**
     * POST /api/teacher/models/{key}/batch-delete 与 POST /api/student/models/{key}/batch-delete：批量删除。
     *
     * @param request 当前请求
     * @param key 模型 key
     * @param body 请求体，含 ids 字符串数组
     * @return 实际删除条数
     */
    @PostMapping({"/api/teacher/models/{key}/batch-delete", "/api/student/models/{key}/batch-delete"})
    public Map<String, Object> batchDelete(HttpServletRequest request, @PathVariable("key") String key,
                                           @RequestBody(required = false) Map<String, Object> body) {
        PortalAuthService.PortalUser user = AuthInterceptor.currentPortal(request);
        List<String> ids = new ArrayList<>();
        if (body != null && body.get("ids") instanceof List<?> list) {
            for (Object item : list) {
                if (item instanceof String s) {
                    ids.add(s);
                }
            }
        }
        return Map.of("deleted", crud.deleteBatch(user, key, ids));
    }
}
