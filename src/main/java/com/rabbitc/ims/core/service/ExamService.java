package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.ModelPermission;
import com.rabbitc.ims.db.query.Query;
import com.rabbitc.ims.security.PermissionSnapshot;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

/**
 * 试卷答题服务：教师出题与分享、允许空答的作答、客观题自动判分、主观题人工评分与最终评分标注。
 *
 * <p>试卷按作答范围与分享关系对学生开放；交卷前一律隐藏标准答案，交卷后按试卷策略决定展示；
 * 单卷占比 0 至 100，补考可指定原试卷与折算比例，多卷按占比直接累加且不自动归一化，
 * 总分上限 100，超比例返回中文警告但不阻止保存。
 */
@Service
public class ExamService {

    /** 公共支撑服务。 */
    private final FileAccessService access;

    /**
     * 构造试卷服务。
     *
     * @param access 身份、审计与元数据支撑服务
     */
    public ExamService(FileAccessService access) {
        this.access = access;
    }

    /** 教师对试卷的访问权限。 */
    private record PaperAccess(boolean owner, boolean canEdit, boolean canView) {}

    /** 主观题作答明细。 */
    private record AnswerDraft(String questionId, String selectedOptions, String textAnswer,
                               BigDecimal score, boolean correct, BigDecimal maxScore) {}

    // ---- 管理端接口 ----

    /**
     * 管理端读取全部试卷及题目数、作答人数、平均分与分享数。
     *
     * @param admin 当前管理端权限快照
     * @return 试卷列表
     */
    public Map<String, Object> adminPapers(PermissionSnapshot admin) {
        requireAdmin(admin);
        return Map.of("papers", assemblePaperRows(loadPapers(null), null));
    }

    /**
     * 管理端新增或修改试卷。
     *
     * @param admin 当前管理端权限快照
     * @param body 试卷参数
     * @param ip 来源地址
     * @return 保存结果
     */
    @Transactional
    public Map<String, Object> adminSavePaper(PermissionSnapshot admin, Map<String, Object> body, String ip) {
        requireAdmin(admin);
        return savePaper(null, admin.uid(), body, ip);
    }

    /**
     * 管理端删除试卷；已有作答时禁止删除。
     *
     * @param admin 当前管理端权限快照
     * @param id 试卷编号
     * @param ip 来源地址
     * @return 删除确认
     */
    @Transactional
    public Map<String, Object> adminDeletePaper(PermissionSnapshot admin, String id, String ip) {
        requireAdmin(admin);
        return deletePaper(id, admin.uid(), null, ip);
    }

    /**
     * 管理端读取指定试卷的题目与选项（含正确答案与参考答案）。
     *
     * @param admin 当前管理端权限快照
     * @param paperId 试卷编号
     * @return 题目列表
     */
    public Map<String, Object> adminQuestions(PermissionSnapshot admin, String paperId) {
        requireAdmin(admin);
        if (paperId == null || paperId.isBlank()) {
            throw ApiError.badRequest("请先选择试卷");
        }
        return Map.of("questions", loadQuestions(paperId, true));
    }

    /**
     * 管理端新增或修改试题，并重算试卷总分。
     *
     * @param admin 当前管理端权限快照
     * @param body 试题参数
     * @param ip 来源地址
     * @return 保存结果
     */
    @Transactional
    public Map<String, Object> adminSaveQuestion(PermissionSnapshot admin, Map<String, Object> body, String ip) {
        requireAdmin(admin);
        return saveQuestion(admin.uid(), null, body, ip);
    }

    /**
     * 管理端删除试题并重算试卷总分；已有作答时禁止删除。
     *
     * @param admin 当前管理端权限快照
     * @param id 试题编号
     * @param ip 来源地址
     * @return 删除确认
     */
    @Transactional
    public Map<String, Object> adminDeleteQuestion(PermissionSnapshot admin, String id, String ip) {
        requireAdmin(admin);
        return deleteQuestion(id, admin.uid(), null, ip);
    }

    /**
     * 管理端考试成绩统计与逐题正确率。
     *
     * @param admin 当前管理端权限快照
     * @param paperId 可选试卷编号
     * @return 成绩统计
     */
    public Map<String, Object> adminStats(PermissionSnapshot admin, String paperId) {
        requireAdmin(admin);
        String filter = blankToNull(paperId);
        List<Map<String, Object>> questions = loadQuestions(filter, true);
        List<Map<String, Object>> attempts = loadAttempts(filter);
        Map<String, String> students = nameMap("disStudent", "name");
        List<Map<String, Object>> answers = loadAnswers(attempts);
        List<BigDecimal> scores = attempts.stream().map(r -> decimal(r, "totalScore")).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("attemptCount", attempts.size());
        out.put("avgScore", FileAccessService.average(scores));
        out.put("passCount", passCount(attempts));
        out.put("attempts", attemptRows(attempts, students));
        out.put("questions", questionAccuracy(questions, answers));
        return out;
    }

    /**
     * 管理端读取所有启用最终评分标注的试卷成绩清单。
     *
     * @param admin 当前管理端权限快照
     * @param paperId 可选试卷编号
     * @return 最终评分清单
     */
    public Map<String, Object> adminFinalMarks(PermissionSnapshot admin, String paperId) {
        requireAdmin(admin);
        String filter = blankToNull(paperId);
        List<Map<String, Object>> papers = loadPapers(true).stream()
            .filter(p -> bool(p, "useForFinalScore", false))
            .filter(p -> filter == null || filter.equals(text(p, "id")))
            .toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("papers", simplePaperRows(papers));
        out.put("marks", finalMarkRows(papers, loadAttempts(null), loadDirectScores(null),
            nameMap("disStudent", "name")));
        return out;
    }

    // ---- 教师端：出题与分享 ----

    /**
     * 教师端读取本人出题及分享给我的试卷，并汇总占比合计与超额警告。
     *
     * @param teacher 当前教师身份
     * @return 试卷列表与比例提示
     */
    public Map<String, Object> teacherPapers(FileAccessService.PortalIdentity teacher) {
        String teacherId = teacher.profileId();
        List<Map<String, Object>> all = loadPapers(null);
        List<Map<String, Object>> shares = loadShares(null);
        BigDecimal totalRatio = BigDecimal.ZERO;
        for (Map<String, Object> paper : all) {
            if (teacherId.equals(text(paper, "ownerTeacherId")) && bool(paper, "useForFinalScore", false)) {
                BigDecimal ratio = decimal(paper, "scoreRatio");
                totalRatio = totalRatio.add(ratio.compareTo(BigDecimal.ZERO) > 0 ? ratio : BigDecimal.valueOf(100));
            }
        }
        List<Map<String, Object>> papers = assemblePaperRows(all, teacherId).stream()
            .filter(row -> bool(row, "canView", false))
            .map(row -> {
                String pid = text(row, "id");
                Map<String, Object> paper = all.stream()
                    .filter(p -> pid.equals(text(p, "id")))
                    .findFirst().orElse(row);
                PaperAccess accessFlag = teacherAccess(teacherId, paper, shares, pid);
                row.put("canEdit", accessFlag.canEdit());
                row.put("isOwner", accessFlag.owner());
                return row;
            }).toList();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("papers", papers);
        out.put("totalRatio", totalRatio);
        out.put("ratioWarning", ratioWarning(totalRatio));
        return out;
    }

    /**
     * 教师端创建或修改试卷，出题教师从登录态注入。
     *
     * @param teacher 当前教师身份
     * @param body 试卷参数
     * @param ip 来源地址
     * @return 保存结果
     */
    @Transactional
    public Map<String, Object> teacherSavePaper(FileAccessService.PortalIdentity teacher,
                                                Map<String, Object> body, String ip) {
        String id = text(body, "id");
        if (!id.isEmpty()) {
            teacherPaperAccessOrErr(teacher.profileId(), id);
        }
        return savePaper(teacher.profileId(), null, body, ip);
    }

    /**
     * 教师端删除本人创建的试卷。
     *
     * @param teacher 当前教师身份
     * @param id 试卷编号
     * @param ip 来源地址
     * @return 删除确认
     */
    @Transactional
    public Map<String, Object> teacherDeletePaper(FileAccessService.PortalIdentity teacher, String id, String ip) {
        return deletePaper(id, null, teacher.profileId(), ip);
    }

    /**
     * 教师端读取试卷题目与标准答案，需有查看或编辑权限。
     *
     * @param teacher 当前教师身份
     * @param paperId 试卷编号
     * @return 题目列表
     */
    public Map<String, Object> teacherQuestions(FileAccessService.PortalIdentity teacher, String paperId) {
        teacherPaperAccessOrErr(teacher.profileId(), paperId);
        return Map.of("questions", loadQuestions(paperId, true));
    }

    /**
     * 教师端新增或修改试题，须有试卷编辑权限。
     *
     * @param teacher 当前教师身份
     * @param body 试题参数
     * @param ip 来源地址
     * @return 保存结果
     */
    @Transactional
    public Map<String, Object> teacherSaveQuestion(FileAccessService.PortalIdentity teacher,
                                                   Map<String, Object> body, String ip) {
        return saveQuestion(null, teacher.profileId(), body, ip);
    }

    /**
     * 教师端删除试题，须有试卷编辑权限。
     *
     * @param teacher 当前教师身份
     * @param id 试题编号
     * @param ip 来源地址
     * @return 删除确认
     */
    @Transactional
    public Map<String, Object> teacherDeleteQuestion(FileAccessService.PortalIdentity teacher,
                                                     String id, String ip) {
        return deleteQuestion(id, null, teacher.profileId(), ip);
    }

    /**
     * 教师端读取可分享的教师列表。
     *
     * @param teacher 当前教师身份
     * @return 教师列表
     */
    public Map<String, Object> teacherTeachers(FileAccessService.PortalIdentity teacher) {
        Query query = Query.of(access.meta("disTeacher"));
        query.orderBy("id", false);
        List<Map<String, Object>> teachers = new ArrayList<>();
        for (Map<String, Object> row : access.rows(query)) {
            String id = text(row, "id");
            if (!id.equals(teacher.profileId())) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", id);
                item.put("name", text(row, "name"));
                item.put("account", text(row, "account"));
                teachers.add(item);
            }
        }
        return Map.of("teachers", teachers);
    }

    /**
     * 教师端读取所带学生列表，供不出卷直评分与远程答辩选择。
     *
     * @param teacher 当前教师身份
     * @return 学生列表
     */
    public Map<String, Object> teacherStudents(FileAccessService.PortalIdentity teacher) {
        Set<String> ids = advisedStudentIds(teacher.profileId());
        Query query = Query.of(access.meta("disStudent"));
        query.orderBy("studentNo", false);
        List<Map<String, Object>> students = new ArrayList<>();
        for (Map<String, Object> row : access.rows(query)) {
            if (ids.contains(text(row, "id"))) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", text(row, "id"));
                item.put("name", text(row, "name"));
                item.put("studentNo", text(row, "studentNo"));
                item.put("cohort", longOf(row, "cohort", 0L));
                students.add(item);
            }
        }
        return Map.of("students", students);
    }

    /**
     * 教师端读取试卷分享名单，仅出题教师可见。
     *
     * @param teacher 当前教师身份
     * @param paperId 试卷编号
     * @return 分享名单
     */
    public Map<String, Object> teacherShares(FileAccessService.PortalIdentity teacher, String paperId) {
        Map<String, Object> paper = findPaper(paperId);
        if (!teacher.profileId().equals(text(paper, "ownerTeacherId"))) {
            throw ApiError.forbidden("只有出题教师可以查看分享名单");
        }
        Map<String, String> names = nameMap("disTeacher", "name");
        List<Map<String, Object>> shares = new ArrayList<>();
        for (Map<String, Object> row : loadShares(paperId)) {
            String teacherId = text(row, "teacherId");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", text(row, "id"));
            item.put("paperId", text(row, "paperId"));
            item.put("teacherId", teacherId);
            item.put("teacherName", names.getOrDefault(teacherId, ""));
            item.put("canEdit", bool(row, "canEdit", false));
            item.put("createdAt", text(row, "createdAt"));
            shares.add(item);
        }
        return Map.of("shares", shares);
    }

    /**
     * 教师端分享试卷给其他老师，重复分享时更新编辑权限。
     *
     * @param teacher 当前教师身份
     * @param paperId 试卷编号
     * @param body 分享参数
     * @param ip 来源地址
     * @return 分享结果
     */
    @Transactional
    public Map<String, Object> teacherShare(FileAccessService.PortalIdentity teacher, String paperId,
                                            Map<String, Object> body, String ip) {
        String teacherId = text(body, "teacherId");
        boolean canEdit = bool(body, "canEdit", false);
        Map<String, Object> paper = findPaper(paperId);
        if (!teacher.profileId().equals(text(paper, "ownerTeacherId"))) {
            throw ApiError.forbidden("只有出题教师可以分享试卷");
        }
        if (teacherId.isEmpty() || teacherId.equals(teacher.profileId())) {
            throw ApiError.badRequest("请选择其他教师接收分享");
        }
        if (access.findOne(access.meta("disTeacher"), teacherId) == null) {
            throw ApiError.notFound("接收分享的教师不存在");
        }
        ModelMeta shareMeta = access.meta("disExamShare");
        Map<String, Object> existing = loadShares(paperId).stream()
            .filter(s -> teacherId.equals(text(s, "teacherId"))).findFirst().orElse(null);
        String shareId;
        if (existing != null) {
            shareId = text(existing, "id");
            access.update(shareMeta, shareId, Map.of("canEdit", canEdit));
        } else {
            shareId = FileAccessService.uuid();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", shareId);
            row.put("paperId", paperId);
            row.put("ownerTeacherId", teacher.profileId());
            row.put("teacherId", teacherId);
            row.put("canEdit", canEdit);
            row.put("createdAt", FileAccessService.now());
            access.insert(shareMeta, row);
        }
        access.audit(teacher.profileId(), "分享试卷", "考试试卷", shareId,
            "试卷：" + paperId + "，接收教师：" + teacherId + "，允许编辑：" + canEdit, ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", shareId);
        out.put("paperId", paperId);
        out.put("teacherId", teacherId);
        out.put("teacherName", nameMap("disTeacher", "name").getOrDefault(teacherId, ""));
        out.put("canEdit", canEdit);
        return out;
    }

    /**
     * 教师端撤销对某位老师的试卷分享。
     *
     * @param teacher 当前教师身份
     * @param paperId 试卷编号
     * @param teacherId 接收分享的教师编号
     * @param ip 来源地址
     * @return 撤销确认
     */
    @Transactional
    public Map<String, Object> teacherUnshare(FileAccessService.PortalIdentity teacher, String paperId,
                                              String teacherId, String ip) {
        Map<String, Object> paper = findPaper(paperId);
        if (!teacher.profileId().equals(text(paper, "ownerTeacherId"))) {
            throw ApiError.forbidden("只有出题教师可以撤销分享");
        }
        Map<String, Object> share = loadShares(paperId).stream()
            .filter(s -> teacherId.equals(text(s, "teacherId"))).findFirst()
            .orElseThrow(() -> ApiError.notFound("分享记录不存在"));
        access.delete(access.meta("disExamShare"), text(share, "id"));
        access.audit(teacher.profileId(), "撤销试卷分享", "考试试卷", paperId, "撤销教师：" + teacherId, ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", true);
        out.put("paperId", paperId);
        out.put("teacherId", teacherId);
        return out;
    }

    /**
     * 教师端查看所带学生的答卷与主观题答案。
     *
     * @param teacher 当前教师身份
     * @param paperId 可选试卷编号
     * @return 答卷列表
     */
    public Map<String, Object> teacherAttempts(FileAccessService.PortalIdentity teacher, String paperId) {
        if (paperId != null && !paperId.isBlank()) {
            teacherPaperAccessOrErr(teacher.profileId(), paperId);
        }
        Set<String> studentIds = advisedStudentIds(teacher.profileId());
        List<Map<String, Object>> attempts = loadAttempts(blankToNull(paperId)).stream()
            .filter(a -> studentIds.contains(text(a, "studentId"))).toList();
        Map<String, String> students = nameMap("disStudent", "name");
        Map<String, String> paperTitles = paperTitleMap();
        List<Map<String, Object>> details = new ArrayList<>();
        for (Map<String, Object> answer : loadAnswers(attempts)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", text(answer, "id"));
            item.put("attemptId", text(answer, "attemptId"));
            item.put("questionId", text(answer, "questionId"));
            item.put("textAnswer", text(answer, "textAnswer"));
            item.put("score", decimal(answer, "score"));
            item.put("correct", bool(answer, "correct", false));
            details.add(item);
        }
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> attempt : attempts) {
            String sid = text(attempt, "studentId");
            String pid = text(attempt, "paperId");
            String attemptId = text(attempt, "id");
            List<Map<String, Object>> subjective = details.stream()
                .filter(d -> attemptId.equals(text(d, "attemptId")) && !text(d, "textAnswer").isEmpty()).toList();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", attemptId);
            row.put("paperId", pid);
            row.put("paperTitle", paperTitles.getOrDefault(pid, ""));
            row.put("studentId", sid);
            row.put("studentName", students.getOrDefault(sid, ""));
            row.put("objectiveScore", decimal(attempt, "objectiveScore"));
            row.put("totalScore", decimal(attempt, "totalScore"));
            row.put("submittedAt", text(attempt, "submittedAt"));
            row.put("subjectiveAnswers", subjective);
            rows.add(row);
        }
        return Map.of("attempts", rows);
    }

    /**
     * 教师端对主观题答案人工给分，并重算该次答卷总分。
     *
     * @param teacher 当前教师身份
     * @param body 评分参数
     * @param ip 来源地址
     * @return 评分结果
     */
    @Transactional
    public Map<String, Object> teacherGrade(FileAccessService.PortalIdentity teacher,
                                            Map<String, Object> body, String ip) {
        String answerId = text(body, "id");
        BigDecimal score = FileAccessService.requireDecimal(body.get("score"), "评分");
        if (answerId.isEmpty() || score.compareTo(BigDecimal.ZERO) < 0) {
            throw ApiError.badRequest("请填写有效的评分");
        }
        ModelMeta answerMeta = access.meta("disExamAnswer");
        Map<String, Object> answer = access.requireOne(answerMeta, answerId);
        Map<String, Object> question = access.requireOne(access.meta("disExamQuestion"), text(answer, "questionId"));
        if (!"TEXT".equals(text(question, "kind"))) {
            throw ApiError.badRequest("只有主观题支持人工评分");
        }
        BigDecimal maxScore = decimal(question, "score");
        if (score.compareTo(maxScore) > 0) {
            throw ApiError.badRequest("评分不能超过本题分值 " + maxScore.toPlainString());
        }
        String attemptId = text(answer, "attemptId");
        Map<String, Object> attempt = access.requireOne(access.meta("disExamAttempt"), attemptId);
        teacherPaperAccessOrErr(teacher.profileId(), text(attempt, "paperId"));
        if (!advisedStudentIds(teacher.profileId()).contains(text(attempt, "studentId"))) {
            throw ApiError.forbidden("只能评阅所带学生的答卷");
        }
        access.update(answerMeta, answerId, Map.of("score", score.toPlainString()));
        Query query = Query.of(answerMeta);
        query.whereEq("attemptId", attemptId);
        BigDecimal total = BigDecimal.ZERO;
        for (Map<String, Object> row : access.rows(query)) {
            total = total.add(decimal(row, "score"));
        }
        total = FileAccessService.round(total, 1);
        access.update(access.meta("disExamAttempt"), attemptId, Map.of("totalScore", total.toPlainString()));
        access.audit(teacher.profileId(), "主观题评分", "考试试卷", answerId,
            "得分：" + score.toPlainString() + "，答卷总分：" + total.toPlainString(), ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("answerId", answerId);
        out.put("attemptId", attemptId);
        out.put("score", score);
        out.put("totalScore", total);
        return out;
    }

    /**
     * 教师端读取可用于最终评分标注的试卷与所带学生的考试得分。
     *
     * @param teacher 当前教师身份
     * @param paperId 可选试卷编号
     * @return 最终评分参考清单
     */
    public Map<String, Object> teacherFinalMarks(FileAccessService.PortalIdentity teacher, String paperId) {
        // ---- 收敛所带学生与可见试卷并加载答卷、直评记录 ----
        String teacherId = teacher.profileId();
        Set<String> studentIds = advisedStudentIds(teacherId);
        List<Map<String, Object>> shares = loadShares(null);
        List<Map<String, Object>> papers = loadPapers(null).stream()
            .filter(p -> teacherAccess(teacherId, p, shares, text(p, "id")).canView()
                && bool(p, "useForFinalScore", false))
            .filter(p -> paperId == null || paperId.isBlank() || paperId.equals(text(p, "id")))
            .toList();
        List<Map<String, Object>> attempts = loadAttempts(null).stream()
            .filter(a -> studentIds.contains(text(a, "studentId"))).toList();
        Map<String, String> students = nameMap("disStudent", "name");
        List<Map<String, Object>> directs = loadDirectScores(null);
        // ---- 按答卷汇总折算标注并补齐直评记录 ----
        List<Map<String, Object>> marks = new ArrayList<>();
        for (Map<String, Object> mark : finalMarkRows(papers, attempts, directs, students)) {
            if (bool(mark, "useForFinalScore", false)) {
                marks.add(mark);
            }
        }
        for (Map<String, Object> direct : directs) {
            String pid = text(direct, "paperId");
            String sid = text(direct, "studentId");
            if (!studentIds.contains(sid) || papers.stream().noneMatch(p -> pid.equals(text(p, "id")))) {
                continue;
            }
            Map<String, Object> paper = papers.stream().filter(p -> pid.equals(text(p, "id")))
                .findFirst().orElse(Map.of());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("paperId", pid);
            item.put("paperTitle", text(paper, "title"));
            item.put("attemptId", "");
            item.put("studentId", sid);
            item.put("studentName", students.getOrDefault(sid, ""));
            item.put("rawScore", decimal(direct, "score"));
            item.put("fullScore", 100);
            item.put("examScore", decimal(direct, "score"));
            item.put("submittedAt", text(direct, "createdAt"));
            item.put("useForFinalScore", true);
            item.put("source", "DIRECT");
            item.put("sourceLabel", text(direct, "scoreMode"));
            marks.add(item);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("papers", simplePaperRows(papers));
        out.put("marks", marks);
        return out;
    }

    /**
     * 教师端把启用最终评分标注的试卷得分折算为百分制写入成绩表。
     *
     * @param teacher 当前教师身份
     * @param body 标注参数，可选 studentIds
     * @param ip 来源地址
     * @return 标注明细
     */
    @Transactional
    public Map<String, Object> teacherAnnotateFinalMarks(FileAccessService.PortalIdentity teacher,
                                                         Map<String, Object> body, String ip) {
        // ---- 试卷权限、最终标注开关与学生范围校验 ----
        String paperId = text(body, "paperId");
        Map<String, Object> paper = findPaper(paperId);
        teacherPaperAccessOrErr(teacher.profileId(), paperId);
        if (!bool(paper, "useForFinalScore", false)) {
            throw ApiError.badRequest("该试卷未启用最终评分标注");
        }
        BigDecimal fullScore = decimal(paper, "totalScore");
        Set<String> advised = advisedStudentIds(teacher.profileId());
        Set<String> selected = new TreeSet<>();
        if (body.get("studentIds") instanceof List<?> list) {
            for (Object item : list) {
                String sid = FileAccessService.text(item);
                if (!sid.isEmpty()) {
                    selected.add(sid);
                }
            }
        } else {
            selected.addAll(advised);
        }
        for (String sid : selected) {
            if (!advised.contains(sid)) {
                throw ApiError.forbidden("只能标注所带学生的成绩");
            }
        }
        // ---- 汇总直评记录与答卷得分并折算为百分制 ----
        Map<String, Object[]> entries = new TreeMap<>();
        for (Map<String, Object> direct : loadDirectScores(paperId)) {
            String sid = text(direct, "studentId");
            if (selected.contains(sid)) {
                entries.put(sid, new Object[]{decimal(direct, "score"), BigDecimal.valueOf(100),
                    text(direct, "scoreMode"), "DIRECT"});
            }
        }
        for (Map<String, Object> attempt : loadAttempts(paperId)) {
            String sid = text(attempt, "studentId");
            if (!selected.contains(sid) || entries.containsKey(sid)) {
                continue;
            }
            BigDecimal raw = decimal(attempt, "totalScore");
            BigDecimal normalized = normalizeScore(raw, fullScore);
            entries.put(sid, new Object[]{normalized, raw, "EXAM", "EXAM"});
        }
        if (entries.isEmpty()) {
            throw ApiError.badRequest("所选学生尚无该试卷的作答或直评记录");
        }
        // ---- 写入加权考试标注并汇总 ----
        Map<String, String> thesisByStudent = thesisPaperByStudent();
        List<Map<String, Object>> marks = new ArrayList<>();
        for (Map.Entry<String, Object[]> entry : entries.entrySet()) {
            String sid = entry.getKey();
            String thesisId = thesisByStudent.get(sid);
            if (thesisId == null) {
                continue;
            }
            Object[] values = entry.getValue();
            BigDecimal normalized = (BigDecimal) values[0];
            BigDecimal raw = (BigDecimal) values[1];
            String sourceLabel = String.valueOf(values[2]);
            String source = String.valueOf(values[3]);
            writeExamScore(thesisId, sid);
            Map<String, Object> weighted = weightedExamScore(sid);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("studentId", sid);
            item.put("thesisPaperId", thesisId);
            item.put("examPaperId", paperId);
            item.put("rawScore", raw);
            item.put("fullScore", "DIRECT".equals(source) ? BigDecimal.valueOf(100) : fullScore);
            item.put("paperExamScore", normalized);
            item.put("rawWeightedScore", weighted.get("rawScore"));
            item.put("examScore", weighted.get("examScore"));
            item.put("capped", weighted.get("capped"));
            item.put("breakdown", weighted.get("breakdown"));
            item.put("source", source);
            item.put("sourceLabel", sourceLabel);
            marks.add(item);
        }
        if (marks.isEmpty()) {
            throw ApiError.badRequest("所选学生缺少毕业论文记录，无法标注");
        }
        access.audit(teacher.profileId(), "最终评分标注", "考试试卷", paperId,
            "标注人数：" + marks.size(), ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paperId", paperId);
        out.put("count", marks.size());
        out.put("marks", marks);
        return out;
    }

    /**
     * 教师端读取不出卷直给满分或零分的记录。
     *
     * @param teacher 当前教师身份
     * @param paperId 可选试卷编号
     * @return 直评分列表
     */
    public Map<String, Object> teacherDirectScores(FileAccessService.PortalIdentity teacher, String paperId) {
        if (paperId != null && !paperId.isBlank()) {
            teacherPaperAccessOrErr(teacher.profileId(), paperId);
        }
        Map<String, String> students = nameMap("disStudent", "name");
        Set<String> advised = advisedStudentIds(teacher.profileId());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> row : loadDirectScores(blankToNull(paperId))) {
            String sid = text(row, "studentId");
            if (!advised.contains(sid)) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", text(row, "id"));
            item.put("paperId", text(row, "paperId"));
            item.put("studentId", sid);
            item.put("studentName", students.getOrDefault(sid, ""));
            item.put("teacherId", text(row, "teacherId"));
            item.put("scoreMode", text(row, "scoreMode"));
            item.put("score", decimal(row, "score"));
            item.put("remark", text(row, "remark"));
            item.put("createdAt", text(row, "createdAt"));
            rows.add(item);
        }
        return Map.of("directScores", rows);
    }

    /**
     * 教师端不出卷时直接给满分或零分，作为试卷评价计入最终评分标注。
     *
     * @param teacher 当前教师身份
     * @param body 直评分参数
     * @param ip 来源地址
     * @return 直评分结果
     */
    @Transactional
    public Map<String, Object> teacherSaveDirectScore(FileAccessService.PortalIdentity teacher,
                                                      Map<String, Object> body, String ip) {
        // ---- 权限、直评分模式、所带学生与未作答校验 ----
        String paperId = text(body, "paperId");
        String studentId = text(body, "studentId");
        String mode = text(body, "mode").toUpperCase(Locale.ROOT);
        String remark = text(body, "remark");
        Map<String, Object> paper = findPaper(paperId);
        teacherPaperAccessOrErr(teacher.profileId(), paperId);
        if (!bool(paper, "useForFinalScore", false)) {
            throw ApiError.badRequest("只有启用最终评分标注的试卷支持直给满分或零分");
        }
        if (!Set.of("FULL", "ZERO").contains(mode)) {
            throw ApiError.badRequest("不出卷评价只能选择满分或零分");
        }
        if (studentId.isEmpty() || !advisedStudentIds(teacher.profileId()).contains(studentId)) {
            throw ApiError.forbidden("只能评价所带学生");
        }
        if (remark.codePointCount(0, remark.length()) > FileAccessService.MAX_TEXT_LEN) {
            throw ApiError.badRequest("评价说明最长 255 个字符");
        }
        if (loadAttempts(paperId).stream().anyMatch(a -> studentId.equals(text(a, "studentId")))) {
            throw ApiError.conflict("该学生已出卷作答，必须按试卷实际得分计分");
        }
        BigDecimal score = "FULL".equals(mode) ? BigDecimal.valueOf(100) : BigDecimal.ZERO;
        // ---- 写入或更新直评记录并重算考试标注 ----
        ModelMeta meta = access.meta("disExamDirectScore");
        Map<String, Object> existing = loadDirectScores(paperId).stream()
            .filter(d -> studentId.equals(text(d, "studentId"))).findFirst().orElse(null);
        String recordId;
        if (existing != null) {
            recordId = text(existing, "id");
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("scoreMode", mode);
            row.put("score", score.toPlainString());
            row.put("teacherId", teacher.profileId());
            row.put("remark", remark);
            access.update(meta, recordId, row);
        } else {
            recordId = FileAccessService.uuid();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", recordId);
            row.put("paperId", paperId);
            row.put("studentId", studentId);
            row.put("teacherId", teacher.profileId());
            row.put("scoreMode", mode);
            row.put("score", score.toPlainString());
            row.put("remark", remark);
            row.put("createdAt", FileAccessService.now());
            access.insert(meta, row);
        }
        String thesisId = thesisPaperByStudent().get(studentId);
        if (thesisId != null) {
            writeExamScore(thesisId, studentId);
        }
        access.audit(teacher.profileId(), "考试直评分", "考试试卷", recordId,
            "试卷：" + paperId + "，学生：" + studentId + "，评价：" + mode, ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", recordId);
        out.put("paperId", paperId);
        out.put("studentId", studentId);
        out.put("scoreMode", mode);
        out.put("score", score);
        out.put("remark", remark);
        return out;
    }

    /**
     * 教师端撤销不出卷直评分。
     *
     * @param teacher 当前教师身份
     * @param paperId 试卷编号
     * @param studentId 学生编号
     * @param ip 来源地址
     * @return 撤销确认
     */
    @Transactional
    public Map<String, Object> teacherDeleteDirectScore(FileAccessService.PortalIdentity teacher,
                                                        String paperId, String studentId, String ip) {
        teacherPaperAccessOrErr(teacher.profileId(), paperId);
        Map<String, Object> record = loadDirectScores(paperId).stream()
            .filter(d -> studentId.equals(text(d, "studentId"))).findFirst()
            .orElseThrow(() -> ApiError.notFound("直评记录不存在"));
        access.delete(access.meta("disExamDirectScore"), text(record, "id"));
        access.audit(teacher.profileId(), "撤销考试直评分", "考试试卷", paperId,
            "撤销学生：" + studentId, ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", true);
        out.put("paperId", paperId);
        out.put("studentId", studentId);
        return out;
    }

    /**
     * 教师端读取答辩判定清单，便于依据试卷得分判断学生是否通过答辩。
     *
     * @param teacher 当前教师身份
     * @param paperId 可选试卷编号
     * @return 答辩判定清单
     */
    public Map<String, Object> teacherDefenseReviews(FileAccessService.PortalIdentity teacher, String paperId) {
        if (paperId != null && !paperId.isBlank()) {
            teacherPaperAccessOrErr(teacher.profileId(), paperId);
        }
        Set<String> studentIds = advisedStudentIds(teacher.profileId());
        List<Map<String, Object>> papers = loadPapers(null);
        Map<String, String> students = nameMap("disStudent", "name");
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> attempt : loadAttempts(blankToNull(paperId))) {
            if (!studentIds.contains(text(attempt, "studentId"))) {
                continue;
            }
            Map<String, Object> paper = papers.stream().filter(p -> text(p, "id").equals(text(attempt, "paperId")))
                .findFirst().orElse(null);
            if (paper == null || (!bool(paper, "useForFinalScore", false)
                && !"REMOTE_DEFENSE".equals(text(paper, "examMode")))) {
                continue;
            }
            BigDecimal full = decimal(paper, "totalScore");
            BigDecimal raw = decimal(attempt, "totalScore");
            BigDecimal normalized = full.compareTo(BigDecimal.ZERO) > 0 ? normalizeScore(raw, full) : BigDecimal.ZERO;
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("attemptId", text(attempt, "id"));
            item.put("paperId", text(paper, "id"));
            item.put("paperTitle", text(paper, "title"));
            item.put("examMode", text(paper, "examMode"));
            item.put("studentId", text(attempt, "studentId"));
            item.put("studentName", students.getOrDefault(text(attempt, "studentId"), ""));
            item.put("rawScore", raw);
            item.put("fullScore", full);
            item.put("examScore", normalized);
            item.put("defenseResult", text(attempt, "defenseResult"));
            item.put("defenseRemark", text(attempt, "defenseRemark"));
            item.put("submittedAt", text(attempt, "submittedAt"));
            rows.add(item);
        }
        return Map.of("reviews", rows);
    }

    /**
     * 答辩老师依据试卷得分判定学生是否通过答辩，可选同步写入答辩成绩。
     *
     * @param teacher 当前教师身份
     * @param body 判定参数
     * @param ip 来源地址
     * @return 判定结果
     */
    @Transactional
    public Map<String, Object> teacherDefenseReview(FileAccessService.PortalIdentity teacher,
                                                    Map<String, Object> body, String ip) {
        // ---- 参数归属与试卷用途校验 ----
        String attemptId = text(body, "attemptId");
        boolean passed = bool(body, "passed", false);
        String remark = text(body, "remark");
        boolean applyDefenseScore = bool(body, "applyDefenseScore", false);
        if (attemptId.isEmpty()) {
            throw ApiError.badRequest("请选择要判定的答卷");
        }
        if (remark.codePointCount(0, remark.length()) > FileAccessService.MAX_TEXT_LEN) {
            throw ApiError.badRequest("答辩评语最长 255 个字符");
        }
        ModelMeta attemptMeta = access.meta("disExamAttempt");
        Map<String, Object> attempt = access.requireOne(attemptMeta, attemptId);
        String paperId = text(attempt, "paperId");
        Map<String, Object> paper = findPaper(paperId);
        teacherPaperAccessOrErr(teacher.profileId(), paperId);
        if (!bool(paper, "useForFinalScore", false) && !"REMOTE_DEFENSE".equals(text(paper, "examMode"))) {
            throw ApiError.badRequest("该试卷不用于答辩判定");
        }
        String sid = text(attempt, "studentId");
        if (!advisedStudentIds(teacher.profileId()).contains(sid)) {
            throw ApiError.forbidden("只能判定所带学生的答辩");
        }
        BigDecimal full = decimal(paper, "totalScore");
        BigDecimal examScore = full.compareTo(BigDecimal.ZERO) > 0
            ? normalizeScore(decimal(attempt, "totalScore"), full) : BigDecimal.ZERO;
        // ---- 写入答辩判定及可选答辩成绩 ----
        String result = passed ? "PASSED" : "FAILED";
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("defenseResult", result);
        patch.put("defenseRemark", remark);
        access.update(attemptMeta, attemptId, patch);
        boolean defenseWritten = false;
        if (applyDefenseScore && passed) {
            String thesisId = thesisPaperByStudent().get(sid);
            if (thesisId != null) {
                ModelMeta scoreMeta = access.meta("disScore");
                Map<String, Object> existing = access.findOne(scoreMeta, thesisId);
                Map<String, Object> scorePatch = new LinkedHashMap<>();
                scorePatch.put("defenseScore", examScore.toPlainString());
                if (existing != null) {
                    access.update(scoreMeta, thesisId, scorePatch);
                    if (text(existing, "status").isEmpty()) {
                        access.update(scoreMeta, thesisId, Map.of("status", "PENDING"));
                    }
                } else {
                    scorePatch.put("paperId", thesisId);
                    scorePatch.put("status", "PENDING");
                    access.insert(scoreMeta, scorePatch);
                }
                access.recomputeComprehensiveScore(thesisId);
                defenseWritten = true;
            }
        }
        access.audit(teacher.profileId(), "答辩判定", "考试试卷", attemptId,
            "结果：" + result + "，试卷得分：" + examScore.toPlainString() + "，评语：" + remark, ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("attemptId", attemptId);
        out.put("studentId", sid);
        out.put("defenseResult", result);
        out.put("defenseRemark", remark);
        out.put("examScore", examScore);
        out.put("defenseScoreWritten", defenseWritten);
        return out;
    }

    // ---- 学生端 ----

    /**
     * 学生端读取可见试卷与本人作答状态。
     *
     * @param student 当前学生身份
     * @return 可见试卷列表
     */
    public Map<String, Object> studentPapers(FileAccessService.PortalIdentity student) {
        List<Map<String, Object>> attempts = loadAttemptsByStudent(student.profileId());
        List<Map<String, Object>> papers = new ArrayList<>();
        for (Map<String, Object> row : studentVisiblePapers(student.profileId())) {
            String pid = text(row, "id");
            Map<String, Object> mine = attempts.stream()
                .filter(a -> pid.equals(text(a, "paperId"))).findFirst().orElse(null);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", pid);
            item.put("title", text(row, "title"));
            item.put("description", text(row, "description"));
            item.put("totalScore", decimal(row, "totalScore"));
            item.put("passScore", decimal(row, "passScore"));
            item.put("showAnswerAfterSubmit", bool(row, "showAnswerAfterSubmit", false));
            item.put("useForFinalScore", bool(row, "useForFinalScore", false));
            item.put("examMode", text(row, "examMode"));
            item.put("timeLimitMinutes", longOf(row, "timeLimitMinutes", 0L));
            item.put("startAt", text(row, "startAt"));
            item.put("endAt", text(row, "endAt"));
            item.put("scoreRatio", decimalOr(row, "scoreRatio", BigDecimal.valueOf(100)));
            item.put("retakeOfPaperId", text(row, "retakeOfPaperId"));
            item.put("retakeRatio", decimalOr(row, "retakeRatio", BigDecimal.ONE));
            item.put("submitted", mine != null);
            item.put("myScore", mine == null ? null : decimal(mine, "totalScore"));
            item.put("submittedAt", mine == null ? null : text(mine, "submittedAt"));
            papers.add(item);
        }
        return Map.of("papers", papers);
    }

    /**
     * 学生端读取试卷详情；交卷前隐藏答案，交卷后按试卷策略决定展示，首次打开建立计时会话。
     *
     * @param student 当前学生身份
     * @param paperId 试卷编号
     * @return 试卷详情与作答状态
     */
    public Map<String, Object> studentPaper(FileAccessService.PortalIdentity student, String paperId) {
        // ---- 可见性检查、计时会话建立与试题答案脱敏 ----
        Map<String, Object> paper = studentVisiblePaper(student.profileId(), paperId);
        Map<String, Object> mine = loadAttemptsByStudent(student.profileId()).stream()
            .filter(a -> paperId.equals(text(a, "paperId"))).findFirst().orElse(null);
        String startedAt = "";
        if (mine == null) {
            checkOpenWindow(paper);
            startedAt = ensureSession(paperId, student.profileId());
        }
        List<Map<String, Object>> questions = loadQuestions(paperId, true);
        boolean showAnswers = mine != null && bool(paper, "showAnswerAfterSubmit", false);
        List<Map<String, Object>> safeQuestions = questions.stream()
            .map(q -> sanitizeQuestionForStudent(q, showAnswers)).toList();
        // ---- 组装试卷视图与剩余作答时间 ----
        Map<String, Object> paperView = new LinkedHashMap<>();
        paperView.put("id", text(paper, "id"));
        paperView.put("title", text(paper, "title"));
        paperView.put("description", text(paper, "description"));
        paperView.put("totalScore", decimal(paper, "totalScore"));
        paperView.put("passScore", decimal(paper, "passScore"));
        paperView.put("showAnswerAfterSubmit", bool(paper, "showAnswerAfterSubmit", false));
        paperView.put("useForFinalScore", bool(paper, "useForFinalScore", false));
        paperView.put("examMode", text(paper, "examMode"));
        paperView.put("timeLimitMinutes", longOf(paper, "timeLimitMinutes", 0L));
        paperView.put("startAt", text(paper, "startAt"));
        paperView.put("endAt", text(paper, "endAt"));
        paperView.put("scoreRatio", decimalOr(paper, "scoreRatio", BigDecimal.valueOf(100)));
        paperView.put("retakeOfPaperId", text(paper, "retakeOfPaperId"));
        paperView.put("retakeRatio", decimalOr(paper, "retakeRatio", BigDecimal.ONE));
        paperView.put("startedAt", startedAt);
        Long remaining = remainingSeconds(paper, startedAt);
        paperView.put("remainingSeconds", remaining);
        paperView.put("expired", Long.valueOf(0L).equals(remaining));
        // ---- 汇总交卷状态与本人成绩、作答明细 ----
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paper", paperView);
        out.put("questions", safeQuestions);
        out.put("submitted", mine != null);
        out.put("myResult", mine == null ? null : Map.of(
            "id", text(mine, "id"),
            "totalScore", decimal(mine, "totalScore"),
            "passed", isPassed(mine, paper),
            "submittedAt", text(mine, "submittedAt"),
            "showAnswers", showAnswers
        ));
        out.put("myAnswers", mine != null && showAnswers ? studentAnswerDetails(mine, questions) : null);
        return out;
    }

    /**
     * 学生端提交答卷，允许空答；超时不拒绝交卷而是标记强制提交。
     *
     * @param student 当前学生身份
     * @param paperId 试卷编号，覆盖请求体中的试卷编号
     * @param body 作答列表
     * @param ip 来源地址
     * @return 判分结果
     */
    @Transactional
    public Map<String, Object> studentSubmit(FileAccessService.PortalIdentity student, String paperId,
                                             Map<String, Object> body, String ip) {
        // ---- 可见性、开放窗口、计时会话与超时强制提交判定 ----
        Map<String, Object> paper = studentVisiblePaper(student.profileId(), paperId);
        checkOpenWindow(paper);
        String startedAt = ensureSession(paperId, student.profileId());
        long limitMinutes = longOf(paper, "timeLimitMinutes", 0L);
        boolean forcedSubmit = false;
        if (limitMinutes > 0) {
            LocalDateTime start = FileAccessService.parseDateTime(startedAt);
            if (start != null && java.time.Duration.between(start, LocalDateTime.now()).toMinutes() >= limitMinutes) {
                forcedSubmit = true;
            }
        }
        List<Map<String, Object>> questions = loadQuestions(paperId, true);
        if (questions.isEmpty()) {
            throw ApiError.badRequest("该试卷尚未配置试题");
        }
        // ---- 作答去重、试题合法性校验与客观题判分 ----
        if (!(body.get("answers") instanceof List<?> answersInput)) {
            throw ApiError.badRequest("请提交作答列表，未作答题可留空");
        }
        Map<String, Map<String, Object>> inputMap = new LinkedHashMap<>();
        for (Object item : answersInput) {
            if (!(item instanceof Map<?, ?> map)) {
                throw ApiError.badRequest("作答中包含无效或重复的试题编号");
            }
            String qid = FileAccessService.text(map, "questionId");
            if (qid.isEmpty() || inputMap.put(qid, copyMap(map)) != null) {
                throw ApiError.badRequest("作答中包含无效或重复的试题编号");
            }
        }
        for (String qid : inputMap.keySet()) {
            if (questions.stream().noneMatch(q -> qid.equals(text(q, "id")))) {
                throw ApiError.badRequest("作答中包含不存在或已停用的试题");
            }
        }
        boolean showAnswers = bool(paper, "showAnswerAfterSubmit", false);
        List<AnswerDraft> drafts = new ArrayList<>();
        BigDecimal objectiveSum = BigDecimal.ZERO;
        for (Map<String, Object> question : questions) {
            String qid = text(question, "id");
            String kind = text(question, "kind");
            BigDecimal qScore = decimal(question, "score");
            Map<String, Object> input = inputMap.get(qid);
            String selected = "";
            String textAnswer = "";
            BigDecimal score = BigDecimal.ZERO;
            boolean correct = false;
            if ("SINGLE".equals(kind) || "MULTI".equals(kind)) {
                List<String> picked = stringList(input == null ? null : input.get("optionIds"));
                Set<String> unique = new LinkedHashSet<>(picked);
                if (unique.size() != picked.size()) {
                    throw ApiError.badRequest("选项不能重复选择");
                }
                List<Map<String, Object>> options = listOfMaps(question.get("options"));
                List<Map<String, Object>> valid = options.stream()
                    .filter(opt -> picked.contains(text(opt, "id"))).toList();
                if (valid.size() != picked.size()) {
                    throw ApiError.badRequest("所选选项不属于该试题");
                }
                if ("SINGLE".equals(kind) && valid.size() > 1) {
                    throw ApiError.badRequest("单选题只能选择一个选项");
                }
                Set<String> expected = new LinkedHashSet<>();
                for (Map<String, Object> opt : options) {
                    if (bool(opt, "isCorrect", false) && !text(opt, "id").isEmpty()) {
                        expected.add(text(opt, "id"));
                    }
                }
                if (!unique.isEmpty() && unique.equals(expected)) {
                    score = qScore;
                    correct = true;
                    objectiveSum = objectiveSum.add(score);
                }
                selected = String.join(",", picked);
            } else if ("TEXT".equals(kind)) {
                String value = input == null ? "" : FileAccessService.text(input.get("text"));
                if (value.codePointCount(0, value.length()) > FileAccessService.MAX_TEXT_LEN) {
                    throw ApiError.badRequest("主观题答案最长 255 个字符");
                }
                textAnswer = value;
            }
            drafts.add(new AnswerDraft(qid, selected, textAnswer, score, correct, qScore));
        }
        // ---- 重复提交检查 ----
        Query dup = Query.of(access.meta("disExamAttempt"));
        dup.whereEq("paperId", paperId);
        dup.whereEq("studentId", student.profileId());
        if (!access.rows(dup).isEmpty()) {
            throw ApiError.conflict("您已提交过这份试卷，不能重复作答");
        }
        // ---- 同事务写入答卷与作答明细并清理计时会话 ----
        ModelMeta attemptMeta = access.meta("disExamAttempt");
        ModelMeta answerMeta = access.meta("disExamAnswer");
        String attemptId = FileAccessService.uuid();
        String submittedAt = FileAccessService.now();
        Map<String, Object> attemptRow = new LinkedHashMap<>();
        attemptRow.put("id", attemptId);
        attemptRow.put("paperId", paperId);
        attemptRow.put("studentId", student.profileId());
        attemptRow.put("objectiveScore", objectiveSum.toPlainString());
        attemptRow.put("totalScore", objectiveSum.toPlainString());
        attemptRow.put("submittedAt", submittedAt);
        access.insert(attemptMeta, attemptRow);
        List<Map<String, Object>> details = new ArrayList<>();
        for (AnswerDraft draft : drafts) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", FileAccessService.uuid());
            row.put("attemptId", attemptId);
            row.put("questionId", draft.questionId());
            row.put("selectedOptions", draft.selectedOptions());
            row.put("textAnswer", draft.textAnswer());
            row.put("score", draft.score().toPlainString());
            row.put("correct", draft.correct());
            access.insert(answerMeta, row);
            if (showAnswers) {
                Map<String, Object> detail = new LinkedHashMap<>();
                detail.put("questionId", draft.questionId());
                detail.put("score", draft.score());
                detail.put("maxScore", draft.maxScore());
                detail.put("correct", draft.correct());
                details.add(detail);
            }
        }
        Query delSession = Query.of(access.meta("disExamSession"));
        delSession.whereEq("paperId", paperId);
        delSession.whereEq("studentId", student.profileId());
        for (Map<String, Object> session : access.rows(delSession)) {
            access.delete(access.meta("disExamSession"), text(session, "id"));
        }
        access.audit(student.profileId(), "提交试卷", "考试试卷", attemptId,
            "试卷：" + paperId + "，客观得分：" + objectiveSum.toPlainString()
                + (forcedSubmit ? "，超时强制提交" : ""), ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", attemptId);
        out.put("paperId", paperId);
        out.put("objectiveScore", objectiveSum);
        out.put("totalScore", objectiveSum);
        out.put("fullScore", decimal(paper, "totalScore"));
        out.put("passed", objectiveSum.compareTo(decimal(paper, "passScore")) >= 0);
        out.put("submittedAt", submittedAt);
        out.put("showAnswers", showAnswers);
        out.put("forcedSubmit", forcedSubmit);
        out.put("details", details);
        return out;
    }

    // ---- 内部：试卷创建、修改与删除 ----

    /** 管理端或教师端共用的试卷保存逻辑。 */
    private Map<String, Object> savePaper(String ownerTeacherId, String adminId,
                                          Map<String, Object> body, String ip) {
        // ---- 参数解析与业务口径校验 ----
        String id = text(body, "id");
        String title = text(body, "title");
        String description = text(body, "description");
        BigDecimal passScore = FileAccessService.requireDecimal(body.get("passScore"), "及格线");
        boolean enabled = bool(body, "enabled", true);
        String audience = text(body, "audience").toUpperCase(Locale.ROOT);
        if (audience.isEmpty()) {
            audience = ownerTeacherId == null ? "ALL" : "ADVISED";
        }
        if (!Set.of("ADVISED", "ALL").contains(audience)) {
            throw ApiError.badRequest("作答范围仅支持所带学生或全部学生");
        }
        boolean showAnswerAfterSubmit = bool(body, "showAnswerAfterSubmit", false);
        boolean useForFinalScore = bool(body, "useForFinalScore", false);
        String examMode = text(body, "examMode").toUpperCase(Locale.ROOT);
        if (examMode.isEmpty()) {
            examMode = "NORMAL";
        }
        if (!Set.of("NORMAL", "REMOTE_DEFENSE").contains(examMode)) {
            throw ApiError.badRequest("试卷用途仅支持普通测验或远程答辩");
        }
        String targetStudentId = text(body, "targetStudentId");
        int timeLimitMinutes = (int) Math.max(0, Math.min(600, longOf(body, "timeLimitMinutes", 0L)));
        String startAt = text(body, "startAt");
        String endAt = text(body, "endAt");
        if (!startAt.isEmpty() && FileAccessService.parseDateTime(startAt) == null) {
            throw ApiError.badRequest("开放开始时间格式不正确，请使用年-月-日 时:分:秒");
        }
        if (!endAt.isEmpty() && FileAccessService.parseDateTime(endAt) == null) {
            throw ApiError.badRequest("开放截止时间格式不正确，请使用年-月-日 时:分:秒");
        }
        if (!startAt.isEmpty() && !endAt.isEmpty() && startAt.compareTo(endAt) > 0) {
            throw ApiError.badRequest("开放开始时间不能晚于截止时间");
        }
        if ("REMOTE_DEFENSE".equals(examMode)) {
            if (targetStudentId.isEmpty()) {
                throw ApiError.badRequest("远程答辩试卷需要指定学生");
            }
            if (access.findOne(access.meta("disStudent"), targetStudentId) == null) {
                throw ApiError.notFound("指定的学生不存在");
            }
            if (ownerTeacherId != null && !advisedStudentIds(ownerTeacherId).contains(targetStudentId)) {
                throw ApiError.forbidden("只能给所带学生出远程答辩试卷");
            }
        }
        if (title.isEmpty() || title.codePointCount(0, title.length()) > FileAccessService.MAX_TEXT_LEN) {
            throw ApiError.badRequest("试卷名称不能为空且最长 255 个字符");
        }
        if (description.codePointCount(0, description.length()) > FileAccessService.MAX_TEXT_LEN) {
            throw ApiError.badRequest("试卷说明最长 255 个字符");
        }
        if (passScore.compareTo(BigDecimal.ZERO) < 0 || passScore.compareTo(BigDecimal.valueOf(1000)) > 0) {
            throw ApiError.badRequest("及格线需在 0 至 1000 之间");
        }
        BigDecimal scoreRatio = body.containsKey("scoreRatio")
            ? FileAccessService.requireDecimal(body.get("scoreRatio"), "占分数比例") : BigDecimal.valueOf(100);
        if (scoreRatio.compareTo(BigDecimal.ZERO) < 0 || scoreRatio.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw ApiError.badRequest("试卷占分数比例需在 0 至 100 之间");
        }
        String retakeOfPaperId = text(body, "retakeOfPaperId");
        BigDecimal retakeRatio = body.containsKey("retakeRatio")
            ? FileAccessService.requireDecimal(body.get("retakeRatio"), "补考折算比例") : BigDecimal.ONE;
        if (retakeRatio.compareTo(BigDecimal.ZERO) < 0 || retakeRatio.compareTo(BigDecimal.ONE) > 0) {
            throw ApiError.badRequest("补考折算比例需在 0 至 1 之间");
        }
        if (!retakeOfPaperId.isEmpty()) {
            if (retakeOfPaperId.equals(id)) {
                throw ApiError.badRequest("补考试卷不能关联自身");
            }
            Map<String, Object> original = findPaper(retakeOfPaperId);
            if (!text(original, "retakeOfPaperId").isEmpty()) {
                throw ApiError.badRequest("补考试卷不能再作为其他补考试卷的原试卷");
            }
        }
        ModelMeta meta = access.meta("disExamPaper");
        String paperId;
        if (id.isEmpty()) {
            paperId = FileAccessService.uuid();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", paperId);
            row.put("title", title);
            row.put("description", description);
            row.put("totalScore", "0");
            row.put("passScore", passScore.toPlainString());
            row.put("enabled", enabled);
            row.put("createdAt", FileAccessService.now());
            row.put("ownerTeacherId", ownerTeacherId == null ? "" : ownerTeacherId);
            row.put("audience", audience);
            row.put("showAnswerAfterSubmit", showAnswerAfterSubmit);
            row.put("useForFinalScore", useForFinalScore);
            row.put("examMode", examMode);
            row.put("targetStudentId", targetStudentId);
            row.put("timeLimitMinutes", timeLimitMinutes);
            row.put("startAt", startAt);
            row.put("endAt", endAt);
            row.put("scoreRatio", scoreRatio.toPlainString());
            row.put("retakeOfPaperId", retakeOfPaperId);
            row.put("retakeRatio", retakeRatio.toPlainString());
            access.insert(meta, row);
        } else {
            PaperAccess paperAccess = ownerTeacherId == null
                ? new PaperAccess(true, true, true) : teacherPaperAccessOrErr(ownerTeacherId, id);
            if (!paperAccess.canEdit()) {
                throw ApiError.forbidden("该试卷仅允许出题教师或有编辑授权的老师修改");
            }
            paperId = id;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("title", title);
            row.put("description", description);
            row.put("passScore", passScore.toPlainString());
            row.put("enabled", enabled);
            row.put("audience", audience);
            row.put("showAnswerAfterSubmit", showAnswerAfterSubmit);
            row.put("useForFinalScore", useForFinalScore);
            row.put("examMode", examMode);
            row.put("targetStudentId", targetStudentId);
            row.put("timeLimitMinutes", timeLimitMinutes);
            row.put("startAt", startAt);
            row.put("endAt", endAt);
            row.put("scoreRatio", scoreRatio.toPlainString());
            row.put("retakeOfPaperId", retakeOfPaperId);
            row.put("retakeRatio", retakeRatio.toPlainString());
            access.update(meta, paperId, row);
        }
        access.audit(adminId != null ? adminId : ownerTeacherId == null ? "" : ownerTeacherId,
            id.isEmpty() ? "新增试卷" : "修改试卷", "考试试卷", paperId, title, ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", paperId);
        out.put("title", title);
        out.put("passScore", passScore);
        out.put("audience", audience);
        out.put("showAnswerAfterSubmit", showAnswerAfterSubmit);
        out.put("useForFinalScore", useForFinalScore);
        out.put("examMode", examMode);
        out.put("targetStudentId", targetStudentId);
        out.put("timeLimitMinutes", timeLimitMinutes);
        out.put("startAt", startAt);
        out.put("endAt", endAt);
        out.put("scoreRatio", scoreRatio);
        out.put("retakeOfPaperId", retakeOfPaperId);
        out.put("retakeRatio", retakeRatio);
        // ---- 超比例仅给出中文警告，不阻止保存 ----
        out.put("ratioWarning", ratioWarning(totalRatioForOwner(ownerTeacherId)));
        return out;
    }

    /** 汇总当前教师名下参与最终标注的试卷占比合计，供保存时给出超比例提示。 */
    private BigDecimal totalRatioForOwner(String teacherId) {
        BigDecimal total = BigDecimal.ZERO;
        for (Map<String, Object> paper : loadPapers(null)) {
            if (teacherId != null && !teacherId.isEmpty()
                && !teacherId.equals(text(paper, "ownerTeacherId"))) {
                continue;
            }
            if (bool(paper, "useForFinalScore", false)) {
                BigDecimal ratio = decimal(paper, "scoreRatio");
                total = total.add(ratio != null && ratio.compareTo(BigDecimal.ZERO) > 0
                    ? ratio : BigDecimal.valueOf(100));
            }
        }
        return total;
    }

    /** 删除试卷及其试题、选项和分享记录；已有作答时禁止删除。 */
    private Map<String, Object> deletePaper(String id, String adminId, String teacherId, String ip) {
        if (id == null || id.isBlank()) {
            throw ApiError.badRequest("试卷编号不能为空");
        }
        Map<String, Object> paper = findPaper(id);
        if (teacherId != null && !teacherId.equals(text(paper, "ownerTeacherId"))) {
            throw ApiError.forbidden("只有出题教师可以删除试卷");
        }
        if (!loadAttempts(id).isEmpty()) {
            throw ApiError.conflict("该试卷已有作答记录，不能删除，可改为关闭开放");
        }
        Set<String> questionIds = new TreeSet<>();
        for (Map<String, Object> question : loadQuestions(id, false)) {
            questionIds.add(text(question, "id"));
        }
        ModelMeta optionMeta = access.meta("disExamOption");
        for (Map<String, Object> option : access.rows(Query.of(optionMeta))) {
            if (questionIds.contains(text(option, "questionId"))) {
                access.delete(optionMeta, text(option, "id"));
            }
        }
        for (Map<String, Object> question : loadQuestions(id, false)) {
            access.delete(access.meta("disExamQuestion"), text(question, "id"));
        }
        for (Map<String, Object> share : loadShares(id)) {
            access.delete(access.meta("disExamShare"), text(share, "id"));
        }
        access.delete(access.meta("disExamPaper"), id);
        access.audit(adminId != null ? adminId : teacherId == null ? "" : teacherId,
            adminId != null ? "删除试卷" : "教师删除试卷", "考试试卷", id, "删除未作答试卷", ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", true);
        out.put("id", id);
        return out;
    }

    // ---- 内部：试题创建、修改与删除 ----

    /** 管理端或教师端共用的试题保存逻辑，选项整体替换并重算总分。 */
    private Map<String, Object> saveQuestion(String adminId, String teacherId,
                                             Map<String, Object> body, String ip) {
        // ---- 权限、试卷状态与题目参数校验 ----
        String id = text(body, "id");
        String paperId = text(body, "paperId");
        String title = text(body, "title");
        String kind = text(body, "kind").toUpperCase(Locale.ROOT);
        BigDecimal score = FileAccessService.requireDecimal(body.get("score"), "试题分值");
        int sortNo = (int) Math.max(0, Math.min(100000, longOf(body, "sortNo", 0L)));
        boolean enabled = bool(body, "enabled", true);
        String standardAnswer = text(body, "standardAnswer");
        if (paperId.isEmpty()) {
            throw ApiError.badRequest("请先选择所属试卷");
        }
        if (teacherId != null) {
            PaperAccess paperAccess = teacherPaperAccessOrErr(teacherId, paperId);
            if (!paperAccess.canEdit()) {
                throw ApiError.forbidden("该试卷仅允许出题教师或有编辑授权的老师修改试题");
            }
        }
        Map<String, Object> paper = findPaper(paperId);
        if (id.isEmpty() && !loadAttempts(paperId).isEmpty()) {
            throw ApiError.conflict("该试卷已有作答记录，不能新增试题，可另建试卷");
        }
        if (title.isEmpty() || title.codePointCount(0, title.length()) > FileAccessService.MAX_TEXT_LEN) {
            throw ApiError.badRequest("题干不能为空且最长 255 个字符");
        }
        if (!Set.of("SINGLE", "MULTI", "TEXT").contains(kind)) {
            throw ApiError.badRequest("题型仅支持单选、多选或主观题");
        }
        if (score.compareTo(BigDecimal.ZERO) <= 0 || score.compareTo(BigDecimal.valueOf(100)) > 0) {
            throw ApiError.badRequest("试题分值需在 0 至 100 之间");
        }
        if (standardAnswer.codePointCount(0, standardAnswer.length()) > FileAccessService.MAX_TEXT_LEN) {
            throw ApiError.badRequest("参考答案最长 255 个字符");
        }
        List<Map<String, Object>> options = parseExamOptions(kind, body.get("options"));
        // ---- 写入题目、整体替换选项并重算总分 ----
        ModelMeta questionMeta = access.meta("disExamQuestion");
        ModelMeta optionMeta = access.meta("disExamOption");
        String questionId;
        if (id.isEmpty()) {
            questionId = FileAccessService.uuid();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", questionId);
            row.put("paperId", paperId);
            row.put("title", title);
            row.put("kind", kind);
            row.put("score", score.toPlainString());
            row.put("sortNo", sortNo);
            row.put("enabled", enabled);
            row.put("standardAnswer", standardAnswer);
            access.insert(questionMeta, row);
        } else {
            Map<String, Object> existing = access.requireOne(questionMeta, id);
            String targetPaperId = text(existing, "paperId");
            if (!paperId.equals(targetPaperId)) {
                throw ApiError.badRequest("不能跨试卷修改试题");
            }
            if (teacherId != null) {
                PaperAccess paperAccess = teacherPaperAccessOrErr(teacherId, targetPaperId);
                if (!paperAccess.canEdit()) {
                    throw ApiError.forbidden("该试卷仅允许出题教师或有编辑授权的老师修改试题");
                }
            }
            if (!kind.equals(text(existing, "kind")) && !answersOfQuestion(id).isEmpty()) {
                throw ApiError.conflict("该试题已有作答，不能修改题型");
            }
            questionId = id;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("title", title);
            row.put("kind", kind);
            row.put("score", score.toPlainString());
            row.put("sortNo", sortNo);
            row.put("enabled", enabled);
            row.put("standardAnswer", standardAnswer);
            access.update(questionMeta, questionId, row);
            for (Map<String, Object> option : access.rows(Query.of(optionMeta))) {
                if (questionId.equals(text(option, "questionId"))) {
                    access.delete(optionMeta, text(option, "id"));
                }
            }
        }
        for (int index = 0; index < options.size(); index++) {
            Map<String, Object> option = new LinkedHashMap<>(options.get(index));
            option.put("id", FileAccessService.uuid());
            option.put("questionId", questionId);
            option.put("sortNo", index);
            access.insert(optionMeta, option);
        }
        recomputePaperTotal(paperId);
        access.audit(adminId != null ? adminId : teacherId == null ? "" : teacherId,
            adminId != null ? "保存考试试题" : "教师保存考试试题", "考试试卷", questionId,
            "试卷：" + text(paper, "title") + "，题型：" + kind + "，分值：" + score.toPlainString(), ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", questionId);
        out.put("paperId", paperId);
        out.put("title", title);
        out.put("kind", kind);
        out.put("score", score);
        return out;
    }

    /** 删除试题及其选项并重算试卷总分。 */
    private Map<String, Object> deleteQuestion(String id, String adminId, String teacherId, String ip) {
        ModelMeta questionMeta = access.meta("disExamQuestion");
        Map<String, Object> existing = access.requireOne(questionMeta, id);
        String paperId = text(existing, "paperId");
        if (teacherId != null) {
            PaperAccess paperAccess = teacherPaperAccessOrErr(teacherId, paperId);
            if (!paperAccess.canEdit()) {
                throw ApiError.forbidden("该试卷仅允许出题教师或有编辑授权的老师删除试题");
            }
        }
        if (!answersOfQuestion(id).isEmpty()) {
            throw ApiError.conflict("该试题已有作答，不能删除，可改为停用");
        }
        ModelMeta optionMeta = access.meta("disExamOption");
        for (Map<String, Object> option : access.rows(Query.of(optionMeta))) {
            if (id.equals(text(option, "questionId"))) {
                access.delete(optionMeta, text(option, "id"));
            }
        }
        access.delete(questionMeta, id);
        recomputePaperTotal(paperId);
        access.audit(adminId != null ? adminId : teacherId == null ? "" : teacherId,
            adminId != null ? "删除考试试题" : "教师删除考试试题", "考试试卷", id, paperId, ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", true);
        out.put("id", id);
        return out;
    }

    // ---- 内部读取与权限判定 ----

    /** 按主键读取试卷，空编号或不存在时返回业务错误。 */
    private Map<String, Object> findPaper(String paperId) {
        if (paperId == null || paperId.isBlank()) {
            throw ApiError.badRequest("请先选择试卷");
        }
        return access.requireOne(access.meta("disExamPaper"), paperId);
    }

    /** 校验教师对试卷的查看权限。 */
    private PaperAccess teacherPaperAccessOrErr(String teacherId, String paperId) {
        Map<String, Object> paper = findPaper(paperId);
        List<Map<String, Object>> shares = loadShares(text(paper, "id"));
        PaperAccess result = teacherAccess(teacherId, paper, shares, text(paper, "id"));
        if (!result.canView()) {
            throw ApiError.forbidden("没有该试卷的操作权限，请联系出题教师分享");
        }
        return result;
    }

    /** 按出题人归属与分享记录判定教师权限。 */
    private PaperAccess teacherAccess(String teacherId, Map<String, Object> paper,
                                      List<Map<String, Object>> shares, String paperId) {
        boolean owner = !teacherId.isEmpty() && teacherId.equals(text(paper, "ownerTeacherId"));
        Map<String, Object> share = shares.stream()
            .filter(s -> paperId.equals(text(s, "paperId")) && teacherId.equals(text(s, "teacherId")))
            .findFirst().orElse(null);
        boolean canEdit = owner || (share != null && bool(share, "canEdit", false));
        return new PaperAccess(owner, canEdit, owner || share != null);
    }

    /** 按启用状态、直评排除、指定学生与作答范围计算学生可见试卷。 */
    private List<Map<String, Object>> studentVisiblePapers(String studentId) {
        List<Map<String, Object>> papers = loadPapers(true);
        List<Map<String, Object>> shares = loadShares(null);
        Set<String> myTeachers = studentTeacherIds(studentId);
        List<Map<String, Object>> directs = loadDirectScores(null);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> paper : papers) {
            String pid = text(paper, "id");
            if (directs.stream().anyMatch(d -> pid.equals(text(d, "paperId"))
                && studentId.equals(text(d, "studentId")))) {
                continue;
            }
            if ("REMOTE_DEFENSE".equals(text(paper, "examMode"))) {
                if (studentId.equals(text(paper, "targetStudentId"))) {
                    out.add(paper);
                }
                continue;
            }
            if ("ALL".equals(text(paper, "audience"))) {
                out.add(paper);
                continue;
            }
            String owner = text(paper, "ownerTeacherId");
            if (!owner.isEmpty() && myTeachers.contains(owner)) {
                out.add(paper);
                continue;
            }
            if (shares.stream().anyMatch(s -> pid.equals(text(s, "paperId"))
                && myTeachers.contains(text(s, "teacherId")))) {
                out.add(paper);
            }
        }
        return out;
    }

    /** 校验试卷存在于学生可见集合内。 */
    private Map<String, Object> studentVisiblePaper(String studentId, String paperId) {
        Map<String, Object> paper = findPaper(paperId);
        if (studentVisiblePapers(studentId).stream().noneMatch(p -> paperId.equals(text(p, "id")))) {
            throw ApiError.forbidden("该试卷未向您开放作答");
        }
        return paper;
    }

    /** 按创建时间倒序读取试卷，可按启用状态过滤。 */
    private List<Map<String, Object>> loadPapers(Boolean enabledOnly) {
        Query query = Query.of(access.meta("disExamPaper"));
        if (enabledOnly != null) {
            query.whereEq("enabled", enabledOnly);
        }
        query.orderBy("createdAt", true);
        query.orderBy("id", false);
        return access.rows(query);
    }

    /** 读取启用试题并按需挂载选项与答案标记。 */
    private List<Map<String, Object>> loadQuestions(String paperId, boolean withOptions) {
        Query query = Query.of(access.meta("disExamQuestion"));
        if (paperId != null) {
            query.whereEq("paperId", paperId);
        }
        query.whereEq("enabled", true);
        query.orderBy("sortNo", false);
        query.orderBy("id", false);
        List<Map<String, Object>> rows = access.rows(query);
        List<Map<String, Object>> out = new ArrayList<>();
        Map<String, List<Map<String, Object>>> grouped = new TreeMap<>();
        if (withOptions) {
            Query optionQuery = Query.of(access.meta("disExamOption"));
            optionQuery.orderBy("sortNo", false);
            optionQuery.orderBy("id", false);
            for (Map<String, Object> option : access.rows(optionQuery)) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("id", text(option, "id"));
                item.put("label", text(option, "label"));
                item.put("isCorrect", bool(option, "isCorrect", false));
                item.put("sortNo", longOf(option, "sortNo", 0L));
                grouped.computeIfAbsent(text(option, "questionId"), k -> new ArrayList<>()).add(item);
            }
        }
        for (Map<String, Object> row : rows) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", text(row, "id"));
            item.put("paperId", text(row, "paperId"));
            item.put("title", text(row, "title"));
            item.put("kind", text(row, "kind"));
            item.put("score", decimal(row, "score"));
            item.put("sortNo", longOf(row, "sortNo", 0L));
            item.put("enabled", bool(row, "enabled", true));
            item.put("standardAnswer", text(row, "standardAnswer"));
            item.put("options", withOptions
                ? grouped.getOrDefault(text(row, "id"), List.of()) : List.of());
            out.add(item);
        }
        return out;
    }

    /** 按提交时间倒序读取答卷，可按试卷过滤。 */
    private List<Map<String, Object>> loadAttempts(String paperId) {
        Query query = Query.of(access.meta("disExamAttempt"));
        if (paperId != null) {
            query.whereEq("paperId", paperId);
        }
        query.orderBy("submittedAt", true);
        return access.rows(query);
    }

    /** 读取某学生全部答卷。 */
    private List<Map<String, Object>> loadAttemptsByStudent(String studentId) {
        Query query = Query.of(access.meta("disExamAttempt"));
        query.whereEq("studentId", studentId);
        query.orderBy("submittedAt", true);
        return access.rows(query);
    }

    /** 按答卷编号集合加载作答明细。 */
    private List<Map<String, Object>> loadAnswers(List<Map<String, Object>> attempts) {
        if (attempts.isEmpty()) {
            return List.of();
        }
        Set<String> ids = new TreeSet<>();
        for (Map<String, Object> attempt : attempts) {
            ids.add(text(attempt, "id"));
        }
        Query query = Query.of(access.meta("disExamAnswer"));
        query.orderBy("id", false);
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> answer : access.rows(query)) {
            if (ids.contains(text(answer, "attemptId"))) {
                out.add(answer);
            }
        }
        return out;
    }

    /** 读取试卷分享名单，可按试卷过滤。 */
    private List<Map<String, Object>> loadShares(String paperId) {
        Query query = Query.of(access.meta("disExamShare"));
        if (paperId != null) {
            query.whereEq("paperId", paperId);
        }
        query.orderBy("createdAt", false);
        return access.rows(query);
    }

    /** 判断某试题是否已有作答明细。 */
    private List<Map<String, Object>> answersOfQuestion(String questionId) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> answer : loadAnswers(loadAttempts(null))) {
            if (questionId.equals(text(answer, "questionId"))) {
                out.add(answer);
            }
        }
        return out;
    }

    /** 从论文归属表取得教师所带学生编号集合。 */
    private Set<String> advisedStudentIds(String teacherId) {
        Query query = Query.of(access.meta("disPaper"));
        query.whereEq("teacherId", teacherId);
        Set<String> out = new TreeSet<>();
        for (Map<String, Object> row : access.rows(query)) {
            String sid = text(row, "studentId");
            if (!sid.isEmpty()) {
                out.add(sid);
            }
        }
        return out;
    }

    /** 从论文归属表取得学生关联的指导教师编号集合。 */
    private Set<String> studentTeacherIds(String studentId) {
        Query query = Query.of(access.meta("disPaper"));
        query.whereEq("studentId", studentId);
        Set<String> out = new TreeSet<>();
        for (Map<String, Object> row : access.rows(query)) {
            String tid = text(row, "teacherId");
            if (!tid.isEmpty()) {
                out.add(tid);
            }
        }
        return out;
    }

    /** 构建学生编号到毕业论文编号的映射。 */
    private Map<String, String> thesisPaperByStudent() {
        Map<String, String> out = new TreeMap<>();
        Query query = Query.of(access.meta("disPaper"));
        query.orderBy("id", false);
        for (Map<String, Object> row : access.rows(query)) {
            String sid = text(row, "studentId");
            String pid = text(row, "id");
            if (!sid.isEmpty() && !pid.isEmpty()) {
                out.put(sid, pid);
            }
        }
        return out;
    }

    /** 批量构建编号到姓名的映射，只用于统计展示。 */
    private Map<String, String> nameMap(String key, String nameField) {
        Map<String, String> out = new TreeMap<>();
        Query query = Query.of(access.meta(key));
        query.orderBy("id", false);
        for (Map<String, Object> row : access.rows(query)) {
            String id = text(row, "id");
            if (!id.isEmpty()) {
                out.put(id, text(row, nameField));
            }
        }
        return out;
    }

    /** 构建试卷编号到名称的映射。 */
    private Map<String, String> paperTitleMap() {
        Map<String, String> out = new TreeMap<>();
        for (Map<String, Object> row : loadPapers(null)) {
            out.put(text(row, "id"), text(row, "title"));
        }
        return out;
    }

    /** 汇总启用试题分值并回写试卷总分。 */
    private void recomputePaperTotal(String paperId) {
        Query query = Query.of(access.meta("disExamQuestion"));
        query.whereEq("paperId", paperId);
        query.whereEq("enabled", true);
        BigDecimal total = BigDecimal.ZERO;
        for (Map<String, Object> row : access.rows(query)) {
            total = total.add(decimal(row, "score"));
        }
        access.update(access.meta("disExamPaper"), paperId, Map.of("totalScore", total.toPlainString()));
    }

    /** 按提交时间倒序读取不出卷直评分记录。 */
    private List<Map<String, Object>> loadDirectScores(String paperId) {
        Query query = Query.of(access.meta("disExamDirectScore"));
        if (paperId != null) {
            query.whereEq("paperId", paperId);
        }
        query.orderBy("createdAt", true);
        return access.rows(query);
    }

    /** 读取或创建学生在该试卷的计时会话，返回开始时间。 */
    private String ensureSession(String paperId, String studentId) {
        ModelMeta meta = access.meta("disExamSession");
        Query query = Query.of(meta);
        query.whereEq("paperId", paperId);
        query.whereEq("studentId", studentId);
        query.limit = 1L;
        Map<String, Object> existing = access.first(query);
        if (existing != null) {
            return text(existing, "startedAt");
        }
        String startedAt = FileAccessService.now();
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("id", FileAccessService.uuid());
        row.put("paperId", paperId);
        row.put("studentId", studentId);
        row.put("startedAt", startedAt);
        access.insert(meta, row);
        return startedAt;
    }

    // ---- 加权评分与视图组装 ----

    /** 按学生所有启用最终标注的试卷计算加权考试标注成绩，总分上限 100。 */
    private Map<String, Object> weightedExamScore(String studentId) {
        // ---- 加载启用最终标注的试卷与本人答卷、直评记录 ----
        Query paperQuery = Query.of(access.meta("disExamPaper"));
        paperQuery.whereEq("useForFinalScore", true);
        List<Map<String, Object>> papers = access.rows(paperQuery);
        Query attemptQuery = Query.of(access.meta("disExamAttempt"));
        attemptQuery.whereEq("studentId", studentId);
        List<Map<String, Object>> attempts = access.rows(attemptQuery);
        Query directQuery = Query.of(access.meta("disExamDirectScore"));
        directQuery.whereEq("studentId", studentId);
        List<Map<String, Object>> directs = access.rows(directQuery);
        // ---- 逐卷归一化为百分制并按占比与补考折算累加贡献 ----
        BigDecimal raw = BigDecimal.ZERO;
        BigDecimal totalRatio = BigDecimal.ZERO;
        List<Map<String, Object>> breakdown = new ArrayList<>();
        for (Map<String, Object> paper : papers) {
            BigDecimal ratio = decimal(paper, "scoreRatio");
            if (ratio.compareTo(BigDecimal.ZERO) <= 0) {
                continue;
            }
            totalRatio = totalRatio.add(ratio);
            String pid = text(paper, "id");
            BigDecimal full = decimal(paper, "totalScore");
            BigDecimal retakeRatio = decimalOr(paper, "retakeRatio", BigDecimal.ONE);
            String retakeOf = text(paper, "retakeOfPaperId");
            BigDecimal score;
            String source;
            Map<String, Object> direct = directs.stream().filter(d -> pid.equals(text(d, "paperId")))
                .findFirst().orElse(null);
            Map<String, Object> attempt = attempts.stream().filter(a -> pid.equals(text(a, "paperId")))
                .findFirst().orElse(null);
            if (direct != null) {
                score = decimal(direct, "score");
                source = "DIRECT";
            } else if (attempt != null) {
                score = normalizeScore(decimal(attempt, "totalScore"), full);
                source = "EXAM";
            } else {
                continue;
            }
            BigDecimal contribution = ratio.divide(BigDecimal.valueOf(100), 8, RoundingMode.HALF_UP)
                .multiply(score).multiply(retakeRatio);
            raw = raw.add(contribution);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("paperId", pid);
            item.put("paperTitle", text(paper, "title"));
            item.put("scoreRatio", ratio);
            item.put("retakeRatio", retakeRatio);
            item.put("retakeOfPaperId", retakeOf);
            item.put("isRetake", !retakeOf.isEmpty());
            item.put("rawScore", score);
            item.put("source", source);
            item.put("contribution", FileAccessService.round(contribution, 2));
            breakdown.add(item);
        }
        // ---- 总分封顶 100 分并组装明细 ----
        BigDecimal rawRounded = FileAccessService.round(raw, 1);
        BigDecimal examScore = rawRounded.max(BigDecimal.ZERO).min(BigDecimal.valueOf(100));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rawScore", rawRounded);
        out.put("examScore", examScore);
        out.put("capped", rawRounded.compareTo(BigDecimal.valueOf(100)) > 0);
        out.put("totalRatio", totalRatio);
        out.put("breakdown", breakdown);
        return out;
    }

    /** 写入加权考试标注成绩并重算总评。 */
    private void writeExamScore(String thesisPaperId, String studentId) {
        Map<String, Object> weighted = weightedExamScore(studentId);
        ModelMeta scoreMeta = access.meta("disScore");
        Map<String, Object> existing = access.findOne(scoreMeta, thesisPaperId);
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("examScore", String.valueOf(weighted.get("examScore")));
        if (existing != null) {
            access.update(scoreMeta, thesisPaperId, patch);
            if (text(existing, "status").isEmpty()) {
                access.update(scoreMeta, thesisPaperId, Map.of("status", "PENDING"));
            }
        } else {
            patch.put("paperId", thesisPaperId);
            patch.put("status", "PENDING");
            access.insert(scoreMeta, patch);
        }
        access.recomputeComprehensiveScore(thesisPaperId);
    }

    /** 汇总试卷列表视图，补全出题教师、题目数、作答人数、平均分与分享数。 */
    private List<Map<String, Object>> assemblePaperRows(List<Map<String, Object>> papers, String viewer) {
        // ---- 预加载关联数据并按试卷聚合题目数、得分与分享数 ----
        List<Map<String, Object>> attempts = loadAttempts(null);
        List<Map<String, Object>> questions = loadQuestions(null, false);
        List<Map<String, Object>> shares = loadShares(null);
        Map<String, String> teacherNames = nameMap("disTeacher", "name");
        Map<String, Integer> qByPaper = new TreeMap<>();
        for (Map<String, Object> q : questions) {
            qByPaper.merge(text(q, "paperId"), 1, Integer::sum);
        }
        Map<String, List<BigDecimal>> aByPaper = new TreeMap<>();
        for (Map<String, Object> a : attempts) {
            aByPaper.computeIfAbsent(text(a, "paperId"), k -> new ArrayList<>()).add(decimal(a, "totalScore"));
        }
        Map<String, Integer> sByPaper = new TreeMap<>();
        for (Map<String, Object> s : shares) {
            sByPaper.merge(text(s, "paperId"), 1, Integer::sum);
        }
        // ---- 逐卷组装列表视图并按需要补充访问标志 ----
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : papers) {
            String pid = text(row, "id");
            String owner = text(row, "ownerTeacherId");
            List<BigDecimal> scores = aByPaper.getOrDefault(pid, List.of());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", pid);
            item.put("title", text(row, "title"));
            item.put("description", text(row, "description"));
            item.put("totalScore", decimal(row, "totalScore"));
            item.put("passScore", decimal(row, "passScore"));
            item.put("enabled", bool(row, "enabled", true));
            item.put("createdAt", text(row, "createdAt"));
            item.put("ownerTeacherId", owner);
            item.put("ownerTeacherName", teacherNames.getOrDefault(owner, ""));
            item.put("audience", text(row, "audience"));
            item.put("showAnswerAfterSubmit", bool(row, "showAnswerAfterSubmit", false));
            item.put("useForFinalScore", bool(row, "useForFinalScore", false));
            item.put("examMode", text(row, "examMode"));
            item.put("targetStudentId", text(row, "targetStudentId"));
            item.put("timeLimitMinutes", longOf(row, "timeLimitMinutes", 0L));
            item.put("startAt", text(row, "startAt"));
            item.put("endAt", text(row, "endAt"));
            item.put("scoreRatio", decimalOr(row, "scoreRatio", BigDecimal.valueOf(100)));
            item.put("retakeOfPaperId", text(row, "retakeOfPaperId"));
            item.put("retakeRatio", decimalOr(row, "retakeRatio", BigDecimal.ONE));
            item.put("questionCount", qByPaper.getOrDefault(pid, 0));
            item.put("attemptCount", scores.size());
            item.put("avgScore", FileAccessService.average(scores));
            item.put("shareCount", sByPaper.getOrDefault(pid, 0));
            if (viewer != null) {
                item.put("canView", teacherAccess(viewer, row, shares, pid).canView());
            }
            out.add(item);
        }
        return out;
    }

    /** 生成最终评分标注页的精简试卷清单。 */
    private List<Map<String, Object>> simplePaperRows(List<Map<String, Object>> papers) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> p : papers) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", text(p, "id"));
            item.put("title", text(p, "title"));
            item.put("totalScore", decimal(p, "totalScore"));
            item.put("passScore", decimal(p, "passScore"));
            item.put("showAnswerAfterSubmit", bool(p, "showAnswerAfterSubmit", false));
            item.put("useForFinalScore", bool(p, "useForFinalScore", false));
            out.add(item);
        }
        return out;
    }

    /** 按答卷与直评记录生成最终评分清单。 */
    private List<Map<String, Object>> finalMarkRows(List<Map<String, Object>> papers,
                                                    List<Map<String, Object>> attempts,
                                                    List<Map<String, Object>> directs,
                                                    Map<String, String> students) {
        // ---- 逐答卷匹配试卷并折算百分制成绩与加权贡献 ----
        List<Map<String, Object>> rows = new ArrayList<>();
        for (Map<String, Object> attempt : attempts) {
            String pid = text(attempt, "paperId");
            Map<String, Object> paper = papers.stream().filter(p -> pid.equals(text(p, "id")))
                .findFirst().orElse(null);
            if (paper == null) {
                continue;
            }
            BigDecimal full = decimal(paper, "totalScore");
            BigDecimal raw = decimal(attempt, "totalScore");
            BigDecimal normalized = full.compareTo(BigDecimal.ZERO) > 0
                ? normalizeScore(raw, full) : BigDecimal.ZERO;
            String sid = text(attempt, "studentId");
            BigDecimal ratio = decimalOr(paper, "scoreRatio", BigDecimal.valueOf(100));
            BigDecimal retakeRatio = decimalOr(paper, "retakeRatio", BigDecimal.ONE);
            BigDecimal directScore = directs.stream()
                .filter(d -> pid.equals(text(d, "paperId")) && sid.equals(text(d, "studentId")))
                .findFirst().map(d -> decimal(d, "score")).orElse(null);
            BigDecimal effective = directScore == null ? normalized : directScore;
            BigDecimal contribution = FileAccessService.round(
                ratio.divide(BigDecimal.valueOf(100), 8, RoundingMode.HALF_UP)
                    .multiply(effective).multiply(retakeRatio), 2);
            // ---- 组装最终评分明细行 ----
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("paperId", pid);
            item.put("paperTitle", text(paper, "title"));
            item.put("attemptId", text(attempt, "id"));
            item.put("studentId", sid);
            item.put("studentName", students.getOrDefault(sid, ""));
            item.put("rawScore", raw);
            item.put("fullScore", full);
            item.put("examScore", normalized);
            item.put("scoreRatio", ratio);
            item.put("retakeRatio", retakeRatio);
            item.put("retakeOfPaperId", text(paper, "retakeOfPaperId"));
            item.put("contribution", contribution);
            item.put("directScore", directScore);
            item.put("submittedAt", text(attempt, "submittedAt"));
            item.put("useForFinalScore", bool(paper, "useForFinalScore", false));
            rows.add(item);
        }
        return rows;
    }

    /** 读取某次答卷的作答明细并补全标准答案与选项，仅在允许交卷后查看答案时调用。 */
    private List<Map<String, Object>> studentAnswerDetails(Map<String, Object> attempt,
                                                           List<Map<String, Object>> questions) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> answer : loadAnswers(List.of(attempt))) {
            String qid = text(answer, "questionId");
            Map<String, Object> question = questions.stream().filter(q -> qid.equals(text(q, "id")))
                .findFirst().orElse(Map.of());
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("questionId", qid);
            item.put("selectedOptions", text(answer, "selectedOptions"));
            item.put("textAnswer", text(answer, "textAnswer"));
            item.put("score", decimal(answer, "score"));
            item.put("correct", bool(answer, "correct", false));
            item.put("standardAnswer", text(question, "standardAnswer"));
            item.put("options", question.getOrDefault("options", List.of()));
            out.add(item);
        }
        return out;
    }

    /** 按各试卷及格线统计答卷及格数。 */
    private int passCount(List<Map<String, Object>> attempts) {
        Map<String, BigDecimal> passByPaper = new TreeMap<>();
        for (Map<String, Object> paper : loadPapers(null)) {
            passByPaper.put(text(paper, "id"), decimal(paper, "passScore"));
        }
        int count = 0;
        for (Map<String, Object> attempt : attempts) {
            BigDecimal pass = passByPaper.getOrDefault(text(attempt, "paperId"), BigDecimal.ZERO);
            if (decimal(attempt, "totalScore").compareTo(pass) >= 0) {
                count++;
            }
        }
        return count;
    }

    /** 判断单次答卷总分是否达到所属试卷及格线。 */
    private boolean isPassed(Map<String, Object> attempt, Map<String, Object> paper) {
        return decimal(attempt, "totalScore").compareTo(decimal(paper, "passScore")) >= 0;
    }

    /** 将答卷行转为统计列表视图并补全学生姓名。 */
    private List<Map<String, Object>> attemptRows(List<Map<String, Object>> attempts,
                                                  Map<String, String> students) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> attempt : attempts) {
            String sid = text(attempt, "studentId");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", text(attempt, "id"));
            item.put("paperId", text(attempt, "paperId"));
            item.put("studentName", students.getOrDefault(sid, ""));
            item.put("objectiveScore", decimal(attempt, "objectiveScore"));
            item.put("totalScore", decimal(attempt, "totalScore"));
            item.put("submittedAt", text(attempt, "submittedAt"));
            out.add(item);
        }
        return out;
    }

    /** 按试题统计作答数、答对数、正确率与平均分。 */
    private List<Map<String, Object>> questionAccuracy(List<Map<String, Object>> questions,
                                                       List<Map<String, Object>> answers) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> question : questions) {
            String qid = text(question, "id");
            List<Map<String, Object>> items = answers.stream()
                .filter(a -> qid.equals(text(a, "questionId"))).toList();
            int correct = (int) items.stream().filter(a -> bool(a, "correct", false)).count();
            BigDecimal rate = items.isEmpty() ? BigDecimal.ZERO : FileAccessService.round(
                BigDecimal.valueOf(correct * 100L).divide(BigDecimal.valueOf(items.size()),
                    8, RoundingMode.HALF_UP), 1);
            List<BigDecimal> scores = items.stream().map(a -> decimal(a, "score")).toList();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", qid);
            item.put("title", text(question, "title"));
            item.put("kind", text(question, "kind"));
            item.put("score", decimal(question, "score"));
            item.put("answerCount", items.size());
            item.put("correctCount", correct);
            item.put("correctRate", rate);
            item.put("avgScore", FileAccessService.average(scores));
            out.add(item);
        }
        return out;
    }

    // ---- 纯工具 ----

    /** 当教师名下参与最终标注的试卷占比之和超过 100 时给出警告，不阻止保存。 */
    private static String ratioWarning(BigDecimal total) {
        if (total.compareTo(BigDecimal.valueOf(100)) > 0) {
            return "当前占分数比例合计为 " + total.toPlainString()
                + "%，已超过 100%；系统将按各卷占比直接累加且不自动分配比例（总分上限 100），请确认是否用于补考或加试";
        }
        return "";
    }

    /** 计算试卷剩余答题秒数；未设限时或开始时间无效时返回 null，最小为 0。 */
    private static Long remainingSeconds(Map<String, Object> paper, String startedAt) {
        long limit = longOf(paper, "timeLimitMinutes", 0L);
        LocalDateTime start = FileAccessService.parseDateTime(startedAt);
        if (limit <= 0 || start == null) {
            return null;
        }
        long used = Math.max(0, java.time.Duration.between(start, LocalDateTime.now()).getSeconds());
        return Math.max(0, limit * 60 - used);
    }

    /** 校验当前时间落在试卷开放窗口内；时间格式异常时跳过该边界。 */
    private static void checkOpenWindow(Map<String, Object> paper) {
        LocalDateTime now = LocalDateTime.now();
        LocalDateTime start = FileAccessService.parseDateTime(text(paper, "startAt"));
        LocalDateTime end = FileAccessService.parseDateTime(text(paper, "endAt"));
        if (start != null && now.isBefore(start)) {
            throw ApiError.forbidden("该试卷尚未到开放时间");
        }
        if (end != null && now.isAfter(end)) {
            throw ApiError.forbidden("该试卷开放时间已结束");
        }
    }

    /** 交卷前移除标准答案与选项的正确答案标记。 */
    private static Map<String, Object> sanitizeQuestionForStudent(Map<String, Object> question, boolean showAnswers) {
        Map<String, Object> out = new LinkedHashMap<>(question);
        if (!showAnswers) {
            out.remove("standardAnswer");
            List<Map<String, Object>> options = listOfMaps(out.get("options")).stream()
                .map(opt -> {
                    Map<String, Object> copy = new LinkedHashMap<>(opt);
                    copy.remove("isCorrect");
                    return copy;
                }).toList();
            out.put("options", options);
        }
        return out;
    }

    /** 解析选择题选项，至少有一个正确答案且单选题只能有一个正确答案。 */
    private static List<Map<String, Object>> parseExamOptions(String kind, Object raw) {
        if ("TEXT".equals(kind)) {
            return List.of();
        }
        List<Map<String, Object>> array = listOfMaps(raw);
        if (array.size() < 2 || array.size() > FileAccessService.MAX_OPTIONS) {
            throw ApiError.badRequest("选择题需要配置 2 至 20 个选项");
        }
        int correctCount = 0;
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> item : array) {
            String label = FileAccessService.text(item);
            if (label.isEmpty() || label.codePointCount(0, label.length()) > FileAccessService.MAX_TEXT_LEN) {
                throw ApiError.badRequest("选项内容不能为空且最长 255 个字符");
            }
            boolean isCorrect = bool(item, "isCorrect", false);
            if (isCorrect) {
                correctCount++;
            }
            Map<String, Object> option = new LinkedHashMap<>();
            option.put("label", label);
            option.put("isCorrect", isCorrect);
            out.add(option);
        }
        if (correctCount == 0 || ("SINGLE".equals(kind) && correctCount != 1)) {
            throw ApiError.badRequest("请至少设置一个正确答案，单选题只能有一个正确答案");
        }
        return out;
    }

    /** 把百分制得分按试卷满分归一化并限制在 0 至 100 之间。 */
    private static BigDecimal normalizeScore(BigDecimal raw, BigDecimal full) {
        if (full.compareTo(BigDecimal.ZERO) <= 0) {
            return BigDecimal.ZERO;
        }
        return FileAccessService.round(
            raw.multiply(BigDecimal.valueOf(100)).divide(full, 8, RoundingMode.HALF_UP), 1)
            .max(BigDecimal.ZERO).min(BigDecimal.valueOf(100));
    }

    /** 从对象列表安全提取字符串列表。 */
    private static List<String> stringList(Object raw) {
        List<String> out = new ArrayList<>();
        if (raw instanceof List<?> list) {
            for (Object item : list) {
                String value = FileAccessService.text(item);
                if (!value.isEmpty()) {
                    out.add(value);
                }
            }
        }
        return out;
    }

    /** 从任意对象提取 Map 列表，非列表或非对象项直接跳过。 */
    @SuppressWarnings("unchecked")
    private static List<Map<String, Object>> listOfMaps(Object raw) {
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Map<?, ?> map) {
                out.add((Map<String, Object>) map);
            }
        }
        return out;
    }

    /** 浅拷贝请求中的作答对象，避免修改调用方入参。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> copyMap(Map<?, ?> raw) {
        return new LinkedHashMap<>((Map<String, Object>) raw);
    }

    /** 将空白文本归一为 null，便于可选过滤。 */
    private static String blankToNull(String raw) {
        return raw == null || raw.isBlank() ? null : raw.trim();
    }

    /** 读取字符串或数字字段。 */
    private static String text(Map<?, ?> row, String key) {
        return FileAccessService.text(row, key);
    }

    /** 读取布尔字段。 */
    private static boolean bool(Map<?, ?> row, String key, boolean fallback) {
        return FileAccessService.bool(row, key, fallback);
    }

    /** 读取整数字段。 */
    private static long longOf(Map<?, ?> row, String key, long fallback) {
        return FileAccessService.longOf(row, key, fallback);
    }

    /** 读取小数字段，缺失或格式非法时返回 0。 */
    private static BigDecimal decimal(Map<?, ?> row, String key) {
        return decimalOr(row, key, BigDecimal.ZERO);
    }

    /** 读取小数字段，缺失或格式非法时返回兜底值。 */
    private static BigDecimal decimalOr(Map<?, ?> row, String key, BigDecimal fallback) {
        BigDecimal value = FileAccessService.decimal(row, key);
        return value == null ? fallback : value;
    }

    /** 校验管理端身份并要求达到管理员等级。 */
    private static void requireAdmin(PermissionSnapshot admin) {
        if (admin == null || admin.level() < ModelPermission.ADMIN) {
            throw ApiError.forbidden("没有管理试卷的权限");
        }
    }
}
