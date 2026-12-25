package com.rabbitc.ims.server.controller;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.core.service.FileAccessService;
import com.rabbitc.ims.core.service.SurveyService;
import com.rabbitc.ims.security.PermissionSnapshot;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

import java.util.Map;

/**
 * 指导教师调查问卷接口：管理端配置题目与统计、教师端查看个人平均分、学生端打分。
 *
 * <p>控制器仅负责从请求中提取认证头与来源地址，身份与业务归属由服务层校验；
 * 路径与响应结构与现网一致，不与其他端口的认证路由冲突。
 */
@RestController
public class SurveyController {

    /** 问卷服务。 */
    private final SurveyService survey;
    /** 公共业务支撑服务。 */
    private final FileAccessService access;

    /**
     * 装配调查问卷控制器。
     *
     * @param survey 问卷服务
     * @param access 公共业务支撑服务
     */
    public SurveyController(SurveyService survey, FileAccessService access) {
        this.survey = survey;
        this.access = access;
    }

    /** GET /api/admin/survey/questions：读取调查问卷全部题目与选项。 */
    @GetMapping("/api/admin/survey/questions")
    public Map<String, Object> adminQuestions(HttpServletRequest request) {
        return survey.adminQuestions(admin(request));
    }

    /** POST /api/admin/survey/questions：新增问卷题目。 */
    @PostMapping("/api/admin/survey/questions")
    public Map<String, Object> adminCreateQuestion(HttpServletRequest request,
                                                   @RequestBody(required = false) Map<String, Object> body) {
        return survey.adminSaveQuestion(admin(request), requireBody(body), clientIp(request));
    }

    /** PUT /api/admin/survey/questions/{id}：修改问卷题目，路径编号覆盖请求体。 */
    @PutMapping("/api/admin/survey/questions/{id}")
    public Map<String, Object> adminUpdateQuestion(HttpServletRequest request,
                                                   @PathVariable("id") String id,
                                                   @RequestBody(required = false) Map<String, Object> body) {
        Map<String, Object> data = new java.util.LinkedHashMap<>(requireBody(body));
        data.put("id", id);
        return survey.adminSaveQuestion(admin(request), data, clientIp(request));
    }

    /** DELETE /api/admin/survey/questions/{id}：删除问卷题目。 */
    @DeleteMapping("/api/admin/survey/questions/{id}")
    public Map<String, Object> adminDeleteQuestion(HttpServletRequest request,
                                                   @PathVariable("id") String id) {
        return survey.adminDeleteQuestion(admin(request), id, clientIp(request));
    }

    /** GET /api/admin/survey/stats：读取教师平均分排行与逐题统计。 */
    @GetMapping("/api/admin/survey/stats")
    public Map<String, Object> adminStats(HttpServletRequest request) {
        return survey.adminStats(admin(request));
    }

    /** GET /api/teacher/survey/summary：读取当前教师的问卷统计与答卷明细。 */
    @GetMapping("/api/teacher/survey/summary")
    public Map<String, Object> teacherSummary(HttpServletRequest request) {
        return survey.teacherSummary(portal(request, "teacher"));
    }

    /** GET /api/student/survey/questions：读取问卷题目与本人指导老师。 */
    @GetMapping("/api/student/survey/questions")
    public Map<String, Object> studentQuestions(HttpServletRequest request) {
        return survey.studentQuestions(portal(request, "student"));
    }

    /** POST /api/student/survey/submit：提交对本人指导老师的问卷打分。 */
    @PostMapping("/api/student/survey/submit")
    public Map<String, Object> studentSubmit(HttpServletRequest request,
                                             @RequestBody(required = false) Map<String, Object> body) {
        return survey.studentSubmit(portal(request, "student"), requireBody(body), clientIp(request));
    }

    /** 从请求头重建管理端权限快照并要求达到管理员等级。 */
    private PermissionSnapshot admin(HttpServletRequest request) {
        return access.requireAdmin(request.getHeader("Authorization"));
    }

    /** 从已认证的用户侧身份构建业务身份并核对入口编号。 */
    private FileAccessService.PortalIdentity portal(HttpServletRequest request, String portal) {
        FileAccessService.PortalIdentity identity = FileAccessService.identity(
            com.rabbitc.ims.server.middleware.AuthInterceptor.currentPortal(request));
        if (!portal.equals(identity.portal())) {
            throw ApiError.unauthorized("登录状态与当前入口不匹配，请重新登录");
        }
        return identity;
    }

    /** 要求请求体为 JSON 对象，格式错误按业务 400 返回。 */
    private static Map<String, Object> requireBody(Map<String, Object> body) {
        if (body == null) {
            throw ApiError.badRequest("提交的内容不符合要求");
        }
        return body;
    }

    /** 从请求头提取审计来源地址，不向业务层传递 HTTP 类型。 */
    private static String clientIp(HttpServletRequest request) {
        return FileAccessService.clientIp(request.getHeader("X-Forwarded-For"));
    }
}
