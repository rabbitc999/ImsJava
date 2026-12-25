package com.rabbitc.ims.server.controller;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.core.service.ExamService;
import com.rabbitc.ims.core.service.FileAccessService;
import com.rabbitc.ims.security.PermissionSnapshot;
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

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 试卷答题接口：管理端配置与统计、指导教师出题与分享、学生端在线答题。
 *
 * <p>控制器只提取认证头、查询参数与来源地址，身份与业务归属由服务层校验；
 * 只实现具体业务子路径，不占用三端认证路由。
 */
@RestController
public class ExamController {

    /** 试卷服务。 */
    private final ExamService exam;
    /** 公共业务支撑服务。 */
    private final FileAccessService access;

    /**
     * 装配试卷控制器。
     *
     * @param exam 试卷服务
     * @param access 公共业务支撑服务
     */
    public ExamController(ExamService exam, FileAccessService access) {
        this.exam = exam;
        this.access = access;
    }

    // ---- 管理端接口 ----

    /** GET /api/admin/exam/papers：读取全部试卷。 */
    @GetMapping("/api/admin/exam/papers")
    public Map<String, Object> adminPapers(HttpServletRequest request) {
        return exam.adminPapers(admin(request));
    }

    /** POST /api/admin/exam/papers：新增试卷。 */
    @PostMapping("/api/admin/exam/papers")
    public Map<String, Object> adminCreatePaper(HttpServletRequest request,
                                                @RequestBody(required = false) Map<String, Object> body) {
        return exam.adminSavePaper(admin(request), requireBody(body), clientIp(request));
    }

    /** PUT /api/admin/exam/papers/{id}：修改试卷，路径编号覆盖请求体。 */
    @PutMapping("/api/admin/exam/papers/{id}")
    public Map<String, Object> adminUpdatePaper(HttpServletRequest request,
                                                @PathVariable("id") String id,
                                                @RequestBody(required = false) Map<String, Object> body) {
        return exam.adminSavePaper(admin(request), withId(body, id), clientIp(request));
    }

    /** DELETE /api/admin/exam/papers/{id}：删除试卷。 */
    @DeleteMapping("/api/admin/exam/papers/{id}")
    public Map<String, Object> adminDeletePaper(HttpServletRequest request,
                                                @PathVariable("id") String id) {
        return exam.adminDeletePaper(admin(request), id, clientIp(request));
    }

    /** GET /api/admin/exam/papers/{id}/questions：读取试题与正确答案。 */
    @GetMapping("/api/admin/exam/papers/{id}/questions")
    public Map<String, Object> adminQuestions(HttpServletRequest request,
                                              @PathVariable("id") String id) {
        return exam.adminQuestions(admin(request), id);
    }

    /** POST /api/admin/exam/questions：新增试题。 */
    @PostMapping("/api/admin/exam/questions")
    public Map<String, Object> adminCreateQuestion(HttpServletRequest request,
                                                   @RequestBody(required = false) Map<String, Object> body) {
        return exam.adminSaveQuestion(admin(request), requireBody(body), clientIp(request));
    }

    /** PUT /api/admin/exam/questions/{id}：修改试题，路径编号覆盖请求体。 */
    @PutMapping("/api/admin/exam/questions/{id}")
    public Map<String, Object> adminUpdateQuestion(HttpServletRequest request,
                                                   @PathVariable("id") String id,
                                                   @RequestBody(required = false) Map<String, Object> body) {
        return exam.adminSaveQuestion(admin(request), withId(body, id), clientIp(request));
    }

    /** DELETE /api/admin/exam/questions/{id}：删除试题。 */
    @DeleteMapping("/api/admin/exam/questions/{id}")
    public Map<String, Object> adminDeleteQuestion(HttpServletRequest request,
                                                   @PathVariable("id") String id) {
        return exam.adminDeleteQuestion(admin(request), id, clientIp(request));
    }

    /** GET /api/admin/exam/stats：读取考试成绩统计。 */
    @GetMapping("/api/admin/exam/stats")
    public Map<String, Object> adminStats(HttpServletRequest request,
                                          @RequestParam(value = "paperId", required = false) String paperId) {
        return exam.adminStats(admin(request), emptyIfNull(paperId));
    }

    /** GET /api/admin/exam/final-marks：读取启用最终评分标注的试卷成绩。 */
    @GetMapping("/api/admin/exam/final-marks")
    public Map<String, Object> adminFinalMarks(HttpServletRequest request,
                                               @RequestParam(value = "paperId", required = false) String paperId) {
        return exam.adminFinalMarks(admin(request), emptyIfNull(paperId));
    }

    // ---- 教师端接口 ----

    /** GET /api/teacher/exam/papers：读取本人出题及被分享的试卷。 */
    @GetMapping("/api/teacher/exam/papers")
    public Map<String, Object> teacherPapers(HttpServletRequest request) {
        return exam.teacherPapers(portal(request, "teacher"));
    }

    /** POST /api/teacher/exam/papers：创建试卷。 */
    @PostMapping("/api/teacher/exam/papers")
    public Map<String, Object> teacherCreatePaper(HttpServletRequest request,
                                                  @RequestBody(required = false) Map<String, Object> body) {
        return exam.teacherSavePaper(portal(request, "teacher"), requireBody(body), clientIp(request));
    }

    /** PUT /api/teacher/exam/papers/{id}：修改试卷，路径编号覆盖请求体。 */
    @PutMapping("/api/teacher/exam/papers/{id}")
    public Map<String, Object> teacherUpdatePaper(HttpServletRequest request,
                                                  @PathVariable("id") String id,
                                                  @RequestBody(required = false) Map<String, Object> body) {
        return exam.teacherSavePaper(portal(request, "teacher"), withId(body, id), clientIp(request));
    }

    /** DELETE /api/teacher/exam/papers/{id}：删除本人创建的试卷。 */
    @DeleteMapping("/api/teacher/exam/papers/{id}")
    public Map<String, Object> teacherDeletePaper(HttpServletRequest request,
                                                  @PathVariable("id") String id) {
        return exam.teacherDeletePaper(portal(request, "teacher"), id, clientIp(request));
    }

    /** GET /api/teacher/exam/papers/{id}/questions：读取试题与标准答案。 */
    @GetMapping("/api/teacher/exam/papers/{id}/questions")
    public Map<String, Object> teacherQuestions(HttpServletRequest request,
                                                @PathVariable("id") String id) {
        return exam.teacherQuestions(portal(request, "teacher"), id);
    }

    /** POST /api/teacher/exam/questions：新增试题。 */
    @PostMapping("/api/teacher/exam/questions")
    public Map<String, Object> teacherCreateQuestion(HttpServletRequest request,
                                                     @RequestBody(required = false) Map<String, Object> body) {
        return exam.teacherSaveQuestion(portal(request, "teacher"), requireBody(body), clientIp(request));
    }

    /** PUT /api/teacher/exam/questions/{id}：修改试题。 */
    @PutMapping("/api/teacher/exam/questions/{id}")
    public Map<String, Object> teacherUpdateQuestion(HttpServletRequest request,
                                                     @PathVariable("id") String id,
                                                     @RequestBody(required = false) Map<String, Object> body) {
        return exam.teacherSaveQuestion(portal(request, "teacher"), withId(body, id), clientIp(request));
    }

    /** DELETE /api/teacher/exam/questions/{id}：删除试题。 */
    @DeleteMapping("/api/teacher/exam/questions/{id}")
    public Map<String, Object> teacherDeleteQuestion(HttpServletRequest request,
                                                     @PathVariable("id") String id) {
        return exam.teacherDeleteQuestion(portal(request, "teacher"), id, clientIp(request));
    }

    /** GET /api/teacher/exam/teachers：读取可分享的教师列表。 */
    @GetMapping("/api/teacher/exam/teachers")
    public Map<String, Object> teacherTeachers(HttpServletRequest request) {
        return exam.teacherTeachers(portal(request, "teacher"));
    }

    /** GET /api/teacher/exam/students：读取所带学生列表。 */
    @GetMapping("/api/teacher/exam/students")
    public Map<String, Object> teacherStudents(HttpServletRequest request) {
        return exam.teacherStudents(portal(request, "teacher"));
    }

    /** GET /api/teacher/exam/papers/{id}/shares：读取试卷分享名单。 */
    @GetMapping("/api/teacher/exam/papers/{id}/shares")
    public Map<String, Object> teacherShares(HttpServletRequest request,
                                             @PathVariable("id") String id) {
        return exam.teacherShares(portal(request, "teacher"), id);
    }

    /** POST /api/teacher/exam/papers/{id}/shares：分享试卷给其他教师。 */
    @PostMapping("/api/teacher/exam/papers/{id}/shares")
    public Map<String, Object> teacherShare(HttpServletRequest request,
                                            @PathVariable("id") String id,
                                            @RequestBody(required = false) Map<String, Object> body) {
        return exam.teacherShare(portal(request, "teacher"), id, requireBody(body), clientIp(request));
    }

    /** DELETE /api/teacher/exam/papers/{id}/shares/{teacherId}：撤销试卷分享。 */
    @DeleteMapping("/api/teacher/exam/papers/{id}/shares/{teacherId}")
    public Map<String, Object> teacherUnshare(HttpServletRequest request,
                                              @PathVariable("id") String id,
                                              @PathVariable("teacherId") String teacherId) {
        return exam.teacherUnshare(portal(request, "teacher"), id, teacherId, clientIp(request));
    }

    /** GET /api/teacher/exam/attempts：读取所带学生的答卷与主观题答案。 */
    @GetMapping("/api/teacher/exam/attempts")
    public Map<String, Object> teacherAttempts(HttpServletRequest request,
                                               @RequestParam(value = "paperId", required = false) String paperId) {
        return exam.teacherAttempts(portal(request, "teacher"), emptyIfNull(paperId));
    }

    /** POST /api/teacher/exam/grade：主观题人工评分。 */
    @PostMapping("/api/teacher/exam/grade")
    public Map<String, Object> teacherGrade(HttpServletRequest request,
                                            @RequestBody(required = false) Map<String, Object> body) {
        return exam.teacherGrade(portal(request, "teacher"), requireBody(body), clientIp(request));
    }

    /** GET /api/teacher/exam/final-marks：读取最终评分标注参考。 */
    @GetMapping("/api/teacher/exam/final-marks")
    public Map<String, Object> teacherFinalMarks(HttpServletRequest request,
                                                 @RequestParam(value = "paperId", required = false) String paperId) {
        return exam.teacherFinalMarks(portal(request, "teacher"), emptyIfNull(paperId));
    }

    /** POST /api/teacher/exam/final-marks/annotate：写入考试标注成绩。 */
    @PostMapping("/api/teacher/exam/final-marks/annotate")
    public Map<String, Object> teacherAnnotateFinalMarks(HttpServletRequest request,
                                                         @RequestBody(required = false) Map<String, Object> body) {
        return exam.teacherAnnotateFinalMarks(portal(request, "teacher"), requireBody(body), clientIp(request));
    }

    /** GET /api/teacher/exam/direct-scores：读取不出卷直评记录。 */
    @GetMapping("/api/teacher/exam/direct-scores")
    public Map<String, Object> teacherDirectScores(HttpServletRequest request,
                                                   @RequestParam(value = "paperId", required = false) String paperId) {
        return exam.teacherDirectScores(portal(request, "teacher"), emptyIfNull(paperId));
    }

    /** POST /api/teacher/exam/direct-scores：不出卷时直给满分或零分。 */
    @PostMapping("/api/teacher/exam/direct-scores")
    public Map<String, Object> teacherSaveDirectScore(HttpServletRequest request,
                                                      @RequestBody(required = false) Map<String, Object> body) {
        return exam.teacherSaveDirectScore(portal(request, "teacher"), requireBody(body), clientIp(request));
    }

    /** DELETE /api/teacher/exam/direct-scores/{paperId}/{studentId}：撤销直评分。 */
    @DeleteMapping("/api/teacher/exam/direct-scores/{paperId}/{studentId}")
    public Map<String, Object> teacherDeleteDirectScore(HttpServletRequest request,
                                                        @PathVariable("paperId") String paperId,
                                                        @PathVariable("studentId") String studentId) {
        return exam.teacherDeleteDirectScore(portal(request, "teacher"), paperId, studentId, clientIp(request));
    }

    /** GET /api/teacher/exam/defense/reviews：读取答辩判定清单。 */
    @GetMapping("/api/teacher/exam/defense/reviews")
    public Map<String, Object> teacherDefenseReviews(HttpServletRequest request,
                                                     @RequestParam(value = "paperId", required = false) String paperId) {
        return exam.teacherDefenseReviews(portal(request, "teacher"), emptyIfNull(paperId));
    }

    /** POST /api/teacher/exam/defense/review：依据试卷得分判定答辩是否通过。 */
    @PostMapping("/api/teacher/exam/defense/review")
    public Map<String, Object> teacherDefenseReview(HttpServletRequest request,
                                                    @RequestBody(required = false) Map<String, Object> body) {
        return exam.teacherDefenseReview(portal(request, "teacher"), requireBody(body), clientIp(request));
    }

    // ---- 学生端接口 ----

    /** GET /api/student/exam/papers：读取学生可见试卷。 */
    @GetMapping("/api/student/exam/papers")
    public Map<String, Object> studentPapers(HttpServletRequest request) {
        return exam.studentPapers(portal(request, "student"));
    }

    /** GET /api/student/exam/papers/{id}：读取试卷详情，答案按试卷策略过滤。 */
    @GetMapping("/api/student/exam/papers/{id}")
    public Map<String, Object> studentPaper(HttpServletRequest request,
                                            @PathVariable("id") String id) {
        return exam.studentPaper(portal(request, "student"), id);
    }

    /** POST /api/student/exam/papers/{id}/submit：提交答卷，路径编号覆盖请求体。 */
    @PostMapping("/api/student/exam/papers/{id}/submit")
    public Map<String, Object> studentSubmit(HttpServletRequest request,
                                             @PathVariable("id") String id,
                                             @RequestBody(required = false) Map<String, Object> body) {
        return exam.studentSubmit(portal(request, "student"), id, requireBody(body), clientIp(request));
    }

    // ---- 请求参数提取 ----

    /** 从请求头重建管理端权限快照并要求达到管理员等级。 */
    private PermissionSnapshot admin(HttpServletRequest request) {
        return access.requireAdmin(request.getHeader("Authorization"));
    }

    /** 从已认证的用户侧身份构建业务身份并核对入口编号。 */
    private FileAccessService.PortalIdentity portal(HttpServletRequest request, String portal) {
        FileAccessService.PortalIdentity identity = FileAccessService.identity(
            AuthInterceptor.currentPortal(request));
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

    /** 将路径编号写入请求体，避免重复解析。 */
    private static Map<String, Object> withId(Map<String, Object> body, String id) {
        Map<String, Object> data = new LinkedHashMap<>(requireBody(body));
        data.put("id", id);
        return data;
    }

    /** 读取可选的查询参数，缺失时为空串。 */
    private static String emptyIfNull(String value) {
        return value == null ? "" : value.trim();
    }

    /** 从请求头提取审计来源地址，不向业务层传递 HTTP 类型。 */
    private static String clientIp(HttpServletRequest request) {
        return FileAccessService.clientIp(request.getHeader("X-Forwarded-For"));
    }
}
