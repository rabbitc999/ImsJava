package com.rabbitc.ims.server.controller;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.core.service.DissertationService;
import com.rabbitc.ims.core.service.DissertationService.DownloadSheet;
import com.rabbitc.ims.core.service.DissertationService.PortalIdentity;
import com.rabbitc.ims.server.middleware.AuthInterceptor;
import com.rabbitc.ims.security.PermissionSnapshot;
import jakarta.servlet.http.HttpServletRequest;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.util.Map;

/**
 * 毕业论文全过程管理接口：学生端、教师端与管理端各自校验身份与归属。
 *
 * <p>管理端使用管理身份并要求达到管理员等级；学生端与教师端使用用户侧身份，
 * 由认证服务按入口编号重建权限快照，所有查询在服务端强制注入档案归属。
 * 对外文案一律使用业务语言，不出现实现细节。
 */
@RestController
@RequestMapping("/api")
public class DissertationController {

    /** 毕业论文过程与统计服务。 */
    private final DissertationService service;

    /**
     * 构造毕业论文控制器。
     *
     * @param service 毕业论文业务服务
     */
    public DissertationController(DissertationService service) {
        this.service = service;
    }

    // ---- 学生端接口 ----

    /** GET /api/student/paper：查询本人论文、指导教师与当前过程节点。 */
    @GetMapping("/student/paper")
    public Map<String, Object> studentPaper(HttpServletRequest request) {
        return service.studentPaper(identity(request));
    }

    /** GET /api/student/progress：查询本人过程节点与版本历史。 */
    @GetMapping("/student/progress")
    public Map<String, Object> studentProgress(HttpServletRequest request) {
        return service.studentProgress(identity(request));
    }

    /** POST /api/student/progress：提交本人过程节点材料。 */
    @PostMapping("/student/progress")
    public Map<String, Object> studentSubmitProgress(HttpServletRequest request,
                                                     @RequestBody(required = false) Map<String, Object> body) {
        return service.submitStage(identity(request), "student", requireBody(body), clientIp(request));
    }

    /** GET /api/student/progress/{id}/download：下载本人过程节点的材料信息单。 */
    @GetMapping("/student/progress/{id}/download")
    public ResponseEntity<byte[]> studentProgressDownload(HttpServletRequest request,
                                                           @PathVariable("id") String id) {
        return download(identity(request), "student", id);
    }

    /** GET /api/student/score：查询本人总评成绩与等级。 */
    @GetMapping("/student/score")
    public Map<String, Object> studentScore(HttpServletRequest request) {
        return service.studentScore(identity(request));
    }

    /** GET /api/student/score-windows：读取过程性评价评分窗口。 */
    @GetMapping("/student/score-windows")
    public Map<String, Object> studentScoreWindows(HttpServletRequest request) {
        identity(request);
        return service.scoreWindows();
    }

    // ---- 教师端接口 ----

    /** GET /api/teacher/papers：查询本人所带学生论文。 */
    @GetMapping("/teacher/papers")
    public Map<String, Object> teacherPapers(HttpServletRequest request,
                                             @RequestParam(required = false) Map<String, String> params) {
        return service.teacherPapers(identity(request), queryParams(params));
    }

    /** GET /api/teacher/papers/{id}/progress：查询所带学生论文的过程节点。 */
    @GetMapping("/teacher/papers/{id}/progress")
    public Map<String, Object> teacherPaperProgress(HttpServletRequest request,
                                                    @PathVariable("id") String id) {
        return service.teacherPaperProgress(identity(request), id);
    }

    /** GET /api/teacher/progress/{id}/download：下载所带学生过程节点的材料信息单。 */
    @GetMapping("/teacher/progress/{id}/download")
    public ResponseEntity<byte[]> teacherProgressDownload(HttpServletRequest request,
                                                           @PathVariable("id") String id) {
        return download(identity(request), "teacher", id);
    }

    /** POST /api/teacher/progress/{paperId}/review：审核所带学生的过程节点，路径论文编号覆盖请求体。 */
    @PostMapping("/teacher/progress/{paperId}/review")
    public Map<String, Object> teacherReviewProgress(HttpServletRequest request,
                                                     @PathVariable("paperId") String paperId,
                                                     @RequestBody(required = false) Map<String, Object> body) {
        return service.reviewStage(identity(request), requireBody(body), paperId, clientIp(request));
    }

    /** POST /api/teacher/score：录入所带学生论文成绩与评语。 */
    @PostMapping("/teacher/score")
    public Map<String, Object> teacherSaveScore(HttpServletRequest request,
                                                @RequestBody(required = false) Map<String, Object> body) {
        return service.saveScore(identity(request), requireBody(body), clientIp(request));
    }

    /** GET /api/teacher/score-windows：读取过程性评价评分窗口。 */
    @GetMapping("/teacher/score-windows")
    public Map<String, Object> teacherScoreWindows(HttpServletRequest request) {
        identity(request);
        return service.scoreWindows();
    }

    // ---- 管理端接口 ----

    /** GET /api/admin/dissertation/stats：查询进度与成绩分布统计。 */
    @GetMapping("/admin/dissertation/stats")
    public Map<String, Object> adminStats(HttpServletRequest request,
                                          @RequestParam(required = false) Map<String, String> params) {
        return service.adminStats(admin(request), queryParams(params));
    }

    /** GET /api/admin/dissertation/papers：分页查询论文清单。 */
    @GetMapping("/admin/dissertation/papers")
    public Map<String, Object> adminPapers(HttpServletRequest request,
                                           @RequestParam(required = false) Map<String, String> params) {
        return service.adminPapers(admin(request), queryParams(params));
    }

    /** GET /api/admin/dissertation/config：读取截止日期、评分权重与查重阈值。 */
    @GetMapping("/admin/dissertation/config")
    public Map<String, Object> adminConfig(HttpServletRequest request) {
        admin(request);
        return service.getConfig().toMap();
    }

    /** PUT /api/admin/dissertation/config：保存全局论文配置。 */
    @PutMapping("/admin/dissertation/config")
    public Map<String, Object> adminSaveConfig(HttpServletRequest request,
                                               @RequestBody(required = false) Map<String, Object> body) {
        return service.saveConfig(admin(request), requireBody(body), clientIp(request));
    }

    /** POST /api/admin/dissertation/cohort-weights：保存指定届别的分数比例。 */
    @PostMapping("/admin/dissertation/cohort-weights")
    public Map<String, Object> adminSaveCohortWeights(HttpServletRequest request,
                                                      @RequestBody(required = false) Map<String, Object> body) {
        return service.saveCohortWeights(admin(request), requireBody(body), clientIp(request));
    }

    /** GET /api/admin/dissertation/departments：查询院系字典。 */
    @GetMapping("/admin/dissertation/departments")
    public Map<String, Object> adminDepartments(HttpServletRequest request,
                                                @RequestParam(required = false) Map<String, String> params) {
        return service.adminDepartments(admin(request), queryParams(params));
    }

    /** GET /api/admin/dissertation/classes：查询班级字典。 */
    @GetMapping("/admin/dissertation/classes")
    public Map<String, Object> adminClasses(HttpServletRequest request,
                                            @RequestParam(required = false) Map<String, String> params) {
        return service.adminClasses(admin(request), queryParams(params));
    }

    /** GET /api/admin/dissertation/directions：查询研究方向字典。 */
    @GetMapping("/admin/dissertation/directions")
    public Map<String, Object> adminDirections(HttpServletRequest request,
                                               @RequestParam(required = false) Map<String, String> params) {
        return service.adminDirections(admin(request), queryParams(params));
    }

    /** GET /api/admin/dissertation/teachers：查询指导教师档案。 */
    @GetMapping("/admin/dissertation/teachers")
    public Map<String, Object> adminTeachers(HttpServletRequest request,
                                             @RequestParam(required = false) Map<String, String> params) {
        return service.adminTeachers(admin(request), queryParams(params));
    }

    /** GET /api/admin/dissertation/students：查询毕业学生档案。 */
    @GetMapping("/admin/dissertation/students")
    public Map<String, Object> adminStudents(HttpServletRequest request,
                                             @RequestParam(required = false) Map<String, String> params) {
        return service.adminStudents(admin(request), queryParams(params));
    }

    /** POST /api/admin/dissertation/students/status：批量设置学生学籍状态。 */
    @PostMapping("/admin/dissertation/students/status")
    public Map<String, Object> adminBatchStudentStatus(HttpServletRequest request,
                                                       @RequestBody(required = false) Map<String, Object> body) {
        return service.adminBatchStudentStatus(admin(request), requireBody(body), clientIp(request));
    }

    /** GET /api/admin/dissertation/assignments：读取师生分配概况。 */
    @GetMapping("/admin/dissertation/assignments")
    public Map<String, Object> adminAssignments(HttpServletRequest request,
                                                @RequestParam(required = false) Map<String, String> params) {
        return service.adminAssignmentOverview(admin(request), queryParams(params));
    }

    /** POST /api/admin/dissertation/assign：手动或自动分配指导与答辩老师。 */
    @PostMapping("/admin/dissertation/assign")
    public Map<String, Object> adminAssignTeachers(HttpServletRequest request,
                                                   @RequestBody(required = false) Map<String, Object> body) {
        return service.adminAssignTeachers(admin(request), requireBody(body), clientIp(request));
    }

    // ---- 身份与请求辅助 ----

    /** 从管理端登录态读取权限快照，并校验管理员等级。 */
    private static PermissionSnapshot admin(HttpServletRequest request) {
        PermissionSnapshot snapshot = AuthInterceptor.current(request);
        if (!snapshot.isAdminLevel()) {
            throw ApiError.forbidden("没有查看毕业论文管理的权限");
        }
        return snapshot;
    }

    /** 从用户侧登录态构造业务身份快照，侧别由拦截器强制校验。 */
    private static PortalIdentity identity(HttpServletRequest request) {
        var user = AuthInterceptor.currentPortal(request);
        return new PortalIdentity(user.id(), user.account(), user.name(), user.portal(),
                user.profileId(), user.departmentId(), user.tokenVersion());
    }

    /** 下载过程材料信息单，统一设置文件类型与下载文件名。 */
    private ResponseEntity<byte[]> download(PortalIdentity user, String portal, String id) {
        DownloadSheet sheet = service.downloadProgressMaterial(user, portal, id);
        String encoded = URLEncoder.encode(sheet.fileName(), StandardCharsets.UTF_8)
                .replace("+", "%20");
        return ResponseEntity.ok()
                .contentType(MediaType.parseMediaType(sheet.contentType()))
                .header(HttpHeaders.CONTENT_DISPOSITION,
                        "attachment; filename*=UTF-8''" + encoded)
                .body(sheet.data());
    }

    /** 要求请求体为 JSON 对象，格式错误按业务 400 返回而不透出解析细节。 */
    private static Map<String, Object> requireBody(Map<String, Object> body) {
        if (!(body instanceof Map<?, ?>)) {
            throw ApiError.badRequest("提交的内容不符合要求");
        }
        return body;
    }

    /** 规范化查询参数，避免空指针。 */
    private static Map<String, String> queryParams(Map<String, String> params) {
        return params == null ? Map.of() : params;
    }

    /** 读取客户端来源地址用于审计，缺失时返回空串。 */
    private static String clientIp(HttpServletRequest request) {
        String forwarded = request.getHeader("X-Forwarded-For");
        if (forwarded != null && !forwarded.isBlank()) {
            return forwarded.split(",", 2)[0].trim();
        }
        return request.getRemoteAddr() == null ? "" : request.getRemoteAddr();
    }
}
