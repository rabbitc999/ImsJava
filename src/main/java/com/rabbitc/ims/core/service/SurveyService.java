package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.db.query.Query;
import com.rabbitc.ims.security.PermissionSnapshot;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 指导教师调查问卷服务：管理端配置题目与汇总、教师端查看个人平均分、学生端评价指导老师。
 *
 * <p>题型支持单选（SINGLE）、多选（MULTI）与主观（TEXT）；主观题最少与最多字数按字符数在服务端校验；
 * 问卷平均分只计选择题，主观题不计分；学生只能评价本人论文归属的指导老师，每人每师限一次。
 */
@Service
public class SurveyService {

    /** 公共支撑服务。 */
    private final FileAccessService access;

    /**
     * 构造调查问卷服务。
     *
     * @param access 身份、审计与元数据支撑服务
     */
    public SurveyService(FileAccessService access) {
        this.access = access;
    }

    /**
     * 管理端读取全部问卷题目与选项（含停用题），按排序号升序。
     *
     * @param admin 当前管理端权限快照
     * @return 题目列表
     */
    public Map<String, Object> adminQuestions(PermissionSnapshot admin) {
        requireAdmin(admin);
        return Map.of("questions", loadQuestions(false, true));
    }

    /**
     * 管理端新增或修改题目；选择题需 2 至 20 个选项且分值 0 至 10，已有作答的题目不允许改题型。
     *
     * @param admin 当前管理端权限快照
     * @param body 题目与选项参数
     * @param ip 来源地址
     * @return 保存结果
     */
    @Transactional
    public Map<String, Object> adminSaveQuestion(PermissionSnapshot admin, Map<String, Object> body, String ip) {
        requireAdmin(admin);
        return saveQuestion(body, ip);
    }

    /**
     * 管理端删除题目及其选项；已有作答时禁止删除，应改为停用以免影响历史统计。
     *
     * @param admin 当前管理端权限快照
     * @param id 题目编号
     * @param ip 来源地址
     * @return 删除确认
     */
    @Transactional
    public Map<String, Object> adminDeleteQuestion(PermissionSnapshot admin, String id, String ip) {
        requireAdmin(admin);
        if (id == null || id.isBlank()) {
            throw ApiError.badRequest("题目编号不能为空");
        }
        String questionId = id.trim();
        if (!itemsOfQuestion(questionId).isEmpty()) {
            throw ApiError.conflict("该题目已有作答记录，请改为停用而不是删除");
        }
        ModelMeta optionMeta = access.meta("disSurveyOption");
        Query delOptions = Query.of(optionMeta);
        delOptions.whereEq("questionId", questionId);
        for (Map<String, Object> option : access.rows(Query.of(optionMeta))) {
            if (questionId.equals(FileAccessService.text(option, "questionId"))) {
                access.delete(optionMeta, FileAccessService.text(option, "id"));
            }
        }
        access.delete(access.meta("disSurveyQuestion"), questionId);
        access.audit(admin.uid(), "删除问卷题目", "调查问卷", questionId, "删除未作答题目", ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("deleted", true);
        out.put("id", questionId);
        return out;
    }

    /**
     * 管理端全量统计：教师平均分排行、总体平均分、逐题分布与最近答卷。
     *
     * @param admin 当前管理端权限快照
     * @return 汇总统计
     */
    public Map<String, Object> adminStats(PermissionSnapshot admin) {
        requireAdmin(admin);
        List<Map<String, Object>> submissions = loadSubmissions(null);
        List<Map<String, Object>> questions = loadQuestions(false, true);
        Map<String, String> students = nameMap("disStudent", "name");
        Map<String, String> teachers = nameMap("disTeacher", "name");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("overallAvgScore", averageOf(submissions.stream().map(r -> decimal(r, "avgScore")).toList()));
        out.put("submissionCount", submissions.size());
        out.put("questionCount", questions.size());
        out.put("teachers", teacherStats(submissions, teachers));
        out.put("questions", questionStats(submissions, questions, 10));
        out.put("recent", recentSubmissions(submissions, students, 10));
        return out;
    }

    /**
     * 教师端查看自己的问卷平均分、逐题统计与最近答卷，数据严格限定为评价对象为本人。
     *
     * @param teacher 当前教师身份
     * @return 教师个人统计
     */
    public Map<String, Object> teacherSummary(FileAccessService.PortalIdentity teacher) {
        List<Map<String, Object>> submissions = loadSubmissionsByTeacher(teacher.profileId());
        List<Map<String, Object>> questions = loadQuestions(true, true);
        Map<String, String> students = nameMap("disStudent", "name");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("avgScore", averageOf(submissions.stream().map(r -> decimal(r, "avgScore")).toList()));
        out.put("submissionCount", submissions.size());
        out.put("questions", questionStats(submissions, questions, 20));
        out.put("recent", recentSubmissions(submissions, students, 20));
        return out;
    }

    /**
     * 学生端读取启用题目与本人指导老师；指导老师由论文归属决定，不接受客户端指定。
     *
     * @param student 当前学生身份
     * @return 题目、指导教师与提交状态
     */
    public Map<String, Object> studentQuestions(FileAccessService.PortalIdentity student) {
        String teacherId = advisorOfStudent(student.profileId());
        Map<String, Object> teacher = access.findOne(access.meta("disTeacher"), teacherId);
        Map<String, Object> submitted = loadSubmissions(student.profileId()).stream()
            .filter(row -> teacherId.equals(FileAccessService.text(row, "teacherId")))
            .findFirst().orElse(null);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("questions", loadQuestions(true, true));
        out.put("advisor", teacher == null ? null : Map.of(
            "id", FileAccessService.text(teacher, "id"),
            "name", FileAccessService.text(teacher, "name"),
            "teacherNo", FileAccessService.text(teacher, "teacherNo")
        ));
        out.put("submitted", submitted != null);
        out.put("mySubmission", submitted == null ? null : Map.of(
            "id", FileAccessService.text(submitted, "id"),
            "avgScore", decimal(submitted, "avgScore"),
            "submittedAt", FileAccessService.text(submitted, "submittedAt")
        ));
        return out;
    }

    /**
     * 学生端提交对指导老师的打分；每题取所选选项分值均值，问卷分为所有计分题均值，主观题不计分。
     *
     * @param student 当前学生身份
     * @param body 作答列表
     * @param ip 来源地址
     * @return 答卷得分与提交时间
     */
    @Transactional
    public Map<String, Object> studentSubmit(FileAccessService.PortalIdentity student,
                                             Map<String, Object> body, String ip) {
        // ---- 身份与启用题目加载 ----
        String teacherId = advisorOfStudent(student.profileId());
        List<Map<String, Object>> questions = loadQuestions(true, true);
        if (!(body.get("answers") instanceof List<?> answers)) {
            throw ApiError.badRequest("请提交完整的作答列表");
        }
        Map<String, Map<String, Object>> answerMap = new LinkedHashMap<>();
        for (Object item : answers) {
            if (!(item instanceof Map<?, ?> map)) {
                throw ApiError.badRequest("作答中包含无效的题目编号");
            }
            String qid = FileAccessService.text(map, "questionId");
            if (qid.isEmpty()) {
                throw ApiError.badRequest("作答中包含无效的题目编号");
            }
            if (answerMap.put(qid, copyMap(map)) != null) {
                throw ApiError.badRequest("同一题目不能重复作答");
            }
        }
        // ---- 逐题校验与计分 ----
        List<Map<String, Object>> items = new ArrayList<>();
        BigDecimal scoredSum = BigDecimal.ZERO;
        int scoredCount = 0;
        for (Map<String, Object> question : questions) {
            String qid = FileAccessService.text(question, "id");
            String kind = FileAccessService.text(question, "kind");
            boolean required = FileAccessService.bool(question, "required", false);
            Map<String, Object> answer = answerMap.get(qid);
            String selected = "";
            String textAnswer = "";
            BigDecimal score = BigDecimal.ZERO;
            List<Map<String, Object>> options = listOfMaps(question.get("options"));
            if ("SINGLE".equals(kind) || "MULTI".equals(kind)) {
                List<String> picked = stringList(answer == null ? null : answer.get("optionIds"));
                Set<String> unique = new LinkedHashSet<>(picked);
                if (unique.size() != picked.size()) {
                    throw ApiError.badRequest("选项不能重复选择");
                }
                List<Map<String, Object>> valid = options.stream()
                    .filter(opt -> picked.contains(FileAccessService.text(opt, "id"))).toList();
                if (valid.size() != picked.size()) {
                    throw ApiError.badRequest("所选选项不属于该题目");
                }
                if ("SINGLE".equals(kind) && valid.size() > 1) {
                    throw ApiError.badRequest("单选题只能选择一个选项");
                }
                if ((required || !picked.isEmpty()) && valid.isEmpty()) {
                    throw ApiError.badRequest("请完成必答题");
                }
                if (!valid.isEmpty()) {
                    BigDecimal sum = BigDecimal.ZERO;
                    for (Map<String, Object> opt : valid) {
                        BigDecimal value = decimal(opt, "score");
                        if (value != null) {
                            sum = sum.add(value);
                        }
                    }
                    score = FileAccessService.round(
                        sum.divide(BigDecimal.valueOf(valid.size()), 8, java.math.RoundingMode.HALF_UP), 1);
                    scoredSum = scoredSum.add(score);
                    scoredCount++;
                    selected = String.join(",", picked);
                }
            } else if ("TEXT".equals(kind)) {
                String value = answer == null ? "" : FileAccessService.text(answer.get("text"));
                int minLength = (int) Math.max(0, FileAccessService.longOf(question, "minLength", 0L));
                int configured = (int) Math.max(0, FileAccessService.longOf(question, "maxLength", 0L));
                int maxLength = configured == 0 ? FileAccessService.MAX_TEXT_LEN
                    : Math.min(configured, FileAccessService.MAX_TEXT_LEN);
                if (value.isEmpty()) {
                    if (required) {
                        throw ApiError.badRequest("请完成必答题");
                    }
                } else {
                    int count = value.codePointCount(0, value.length());
                    if (count < minLength) {
                        throw ApiError.badRequest("主观题答案至少需要 " + minLength + " 个字符");
                    }
                    if (count > maxLength) {
                        throw ApiError.badRequest("主观题答案最多 " + maxLength + " 个字符");
                    }
                }
                textAnswer = value;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("questionId", qid);
            item.put("selectedOptions", selected);
            item.put("textAnswer", textAnswer);
            item.put("score", score.toPlainString());
            items.add(item);
        }
        for (String qid : answerMap.keySet()) {
            if (questions.stream().noneMatch(q -> qid.equals(FileAccessService.text(q, "id")))) {
                throw ApiError.badRequest("作答中包含不存在或已停用的题目");
            }
        }
        if (scoredCount == 0) {
            throw ApiError.badRequest("管理员尚未配置计分题，暂不能提交评分");
        }
        BigDecimal avgScore = FileAccessService.round(
            scoredSum.divide(BigDecimal.valueOf(scoredCount), 8, java.math.RoundingMode.HALF_UP), 1);
        // ---- 重复提交检查 ----
        Query dup = Query.of(access.meta("disSurveySubmission"));
        dup.whereEq("studentId", student.profileId());
        dup.whereEq("teacherId", teacherId);
        if (!access.rows(dup).isEmpty()) {
            throw ApiError.conflict("您已经评价过该指导老师，不能重复提交");
        }
        // ---- 同事务写入答卷与作答明细 ----
        String submissionId = FileAccessService.uuid();
        String submittedAt = FileAccessService.now();
        Map<String, Object> submission = new LinkedHashMap<>();
        submission.put("id", submissionId);
        submission.put("studentId", student.profileId());
        submission.put("teacherId", teacherId);
        submission.put("avgScore", avgScore.toPlainString());
        submission.put("submittedAt", submittedAt);
        access.insert(access.meta("disSurveySubmission"), submission);
        ModelMeta itemMeta = access.meta("disSurveyItem");
        for (Map<String, Object> item : items) {
            Map<String, Object> row = new LinkedHashMap<>(item);
            row.put("id", FileAccessService.uuid());
            row.put("submissionId", submissionId);
            access.insert(itemMeta, row);
        }
        access.audit(student.profileId(), "提交指导教师问卷", "调查问卷", submissionId,
            "指导老师编号：" + teacherId + "，平均分：" + avgScore.toPlainString(), ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", submissionId);
        out.put("avgScore", avgScore);
        out.put("submittedAt", submittedAt);
        return out;
    }

    // ---- 内部读取 ----

    /** 按排序号读取题目并按需挂载选项。 */
    private List<Map<String, Object>> loadQuestions(boolean enabledOnly, boolean withOptions) {
        ModelMeta questionMeta = access.meta("disSurveyQuestion");
        Query query = Query.of(questionMeta);
        if (enabledOnly) {
            query.whereEq("enabled", true);
        }
        query.orderBy("sortNo", false);
        query.orderBy("id", false);
        List<Map<String, Object>> rows = access.rows(query);
        if (!withOptions) {
            return rows.stream().map(SurveyService::questionJson).toList();
        }
        Query optionQuery = Query.of(access.meta("disSurveyOption"));
        optionQuery.orderBy("sortNo", false);
        optionQuery.orderBy("id", false);
        Map<String, List<Map<String, Object>>> grouped = new TreeMap<>();
        for (Map<String, Object> option : access.rows(optionQuery)) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", FileAccessService.text(option, "id"));
            item.put("label", FileAccessService.text(option, "label"));
            item.put("score", decimal(option, "score"));
            item.put("sortNo", FileAccessService.longOf(option, "sortNo", 0L));
            grouped.computeIfAbsent(FileAccessService.text(option, "questionId"), k -> new ArrayList<>()).add(item);
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : rows) {
            Map<String, Object> question = questionJson(row);
            question.put("options", grouped.getOrDefault(FileAccessService.text(question, "id"), List.of()));
            out.add(question);
        }
        return out;
    }

    /** 按提交时间倒序读取答卷，可限定学生。 */
    private List<Map<String, Object>> loadSubmissions(String studentId) {
        Query query = Query.of(access.meta("disSurveySubmission"));
        if (studentId != null && !studentId.isBlank()) {
            query.whereEq("studentId", studentId);
        }
        query.orderBy("submittedAt", true);
        return access.rows(query);
    }

    /** 按教师读取评价答卷。 */
    private List<Map<String, Object>> loadSubmissionsByTeacher(String teacherId) {
        Query query = Query.of(access.meta("disSurveySubmission"));
        query.whereEq("teacherId", teacherId);
        query.orderBy("submittedAt", true);
        return access.rows(query);
    }

    /** 探测题目是否已有作答明细。 */
    private List<Map<String, Object>> itemsOfQuestion(String questionId) {
        Query query = Query.of(access.meta("disSurveyItem"));
        query.whereEq("questionId", questionId);
        query.limit = 1L;
        return access.rows(query);
    }

    /** 从论文归属表解析学生的指导老师，禁止学生自选评价对象。 */
    private String advisorOfStudent(String studentId) {
        Query query = Query.of(access.meta("disPaper"));
        query.whereEq("studentId", studentId);
        query.limit = 1L;
        Map<String, Object> paper = access.first(query);
        String teacherId = paper == null ? "" : FileAccessService.text(paper, "teacherId");
        if (teacherId.isEmpty()) {
            throw ApiError.notFound("未找到您的论文指导老师信息，暂时无法评价");
        }
        return teacherId;
    }

    /** 批量读取编号到姓名的映射，只用于统计展示。 */
    private Map<String, String> nameMap(String key, String nameField) {
        Map<String, String> out = new TreeMap<>();
        Query query = Query.of(access.meta(key));
        query.orderBy("id", false);
        for (Map<String, Object> row : access.rows(query)) {
            String id = FileAccessService.text(row, "id");
            if (!id.isEmpty()) {
                out.put(id, FileAccessService.text(row, nameField));
            }
        }
        return out;
    }

    // ---- 保存题目 ----

    /** 管理端保存题目并整体替换选项。 */
    private Map<String, Object> saveQuestion(Map<String, Object> body, String ip) {
        // ---- 参数校验与选项解析 ----
        String id = FileAccessService.text(body, "id");
        String title = FileAccessService.text(body, "title");
        String kind = FileAccessService.text(body, "kind").toUpperCase(java.util.Locale.ROOT);
        boolean required = FileAccessService.bool(body, "required", true);
        boolean enabled = FileAccessService.bool(body, "enabled", true);
        int sortNo = (int) Math.max(0, Math.min(100000, FileAccessService.longOf(body, "sortNo", 0L)));
        int minLength = (int) Math.max(0, Math.min(FileAccessService.MAX_TEXT_LEN,
            FileAccessService.longOf(body, "minLength", 0L)));
        int maxLength = (int) Math.max(0, Math.min(FileAccessService.MAX_TEXT_LEN,
            FileAccessService.longOf(body, "maxLength", 0L)));
        if (title.isEmpty() || title.codePointCount(0, title.length()) > FileAccessService.MAX_TEXT_LEN) {
            throw ApiError.badRequest("题目标题不能为空且最长 255 个字符");
        }
        if (!Set.of("SINGLE", "MULTI", "TEXT").contains(kind)) {
            throw ApiError.badRequest("题型仅支持单选、多选或主观题");
        }
        if (maxLength > 0 && minLength > maxLength) {
            throw ApiError.badRequest("最少字数不能大于最多字数");
        }
        List<Map<String, Object>> options = parseOptions(kind, body.get("options"));
        ModelMeta questionMeta = access.meta("disSurveyQuestion");
        ModelMeta optionMeta = access.meta("disSurveyOption");
        // ---- 写入题目并整体替换选项 ----
        String questionId;
        if (id.isEmpty()) {
            questionId = FileAccessService.uuid();
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", questionId);
            row.put("title", title);
            row.put("kind", kind);
            row.put("required", required);
            row.put("sortNo", sortNo);
            row.put("enabled", enabled);
            row.put("minLength", minLength);
            row.put("maxLength", maxLength);
            row.put("createdAt", FileAccessService.now());
            access.insert(questionMeta, row);
        } else {
            Map<String, Object> existing = access.requireOne(questionMeta, id);
            if (!kind.equals(FileAccessService.text(existing, "kind")) && !itemsOfQuestion(id).isEmpty()) {
                throw ApiError.conflict("该题目已有作答记录，不能修改题型");
            }
            questionId = id;
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("title", title);
            row.put("kind", kind);
            row.put("required", required);
            row.put("sortNo", sortNo);
            row.put("enabled", enabled);
            row.put("minLength", minLength);
            row.put("maxLength", maxLength);
            access.update(questionMeta, questionId, row);
            for (Map<String, Object> option : access.rows(Query.of(optionMeta))) {
                if (questionId.equals(FileAccessService.text(option, "questionId"))) {
                    access.delete(optionMeta, FileAccessService.text(option, "id"));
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
        access.audit("", id.isEmpty() ? "新增问卷题目" : "修改问卷题目", "调查问卷", questionId,
            "标题：" + title + "，题型：" + kind, ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", questionId);
        out.put("title", title);
        out.put("kind", kind);
        out.put("optionCount", options.size());
        return out;
    }

    // ---- 统计聚合 ----

    /** 按教师聚合平均分并降序排行。 */
    private List<Map<String, Object>> teacherStats(List<Map<String, Object>> submissions,
                                                   Map<String, String> teachers) {
        Map<String, List<BigDecimal>> grouped = new TreeMap<>();
        for (Map<String, Object> row : submissions) {
            BigDecimal score = decimal(row, "avgScore");
            if (score != null) {
                grouped.computeIfAbsent(FileAccessService.text(row, "teacherId"), k -> new ArrayList<>()).add(score);
            }
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map.Entry<String, List<BigDecimal>> entry : grouped.entrySet()) {
            if (entry.getKey().isEmpty()) {
                continue;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("teacherId", entry.getKey());
            item.put("teacherName", teachers.getOrDefault(entry.getKey(), ""));
            item.put("avgScore", averageOf(entry.getValue()));
            item.put("submissionCount", entry.getValue().size());
            out.add(item);
        }
        out.sort((a, b) -> decimal(b, "avgScore").compareTo(decimal(a, "avgScore")));
        return out;
    }

    /** 按题目汇总选项分布或主观题文本，主观题不计入均分。 */
    private List<Map<String, Object>> questionStats(List<Map<String, Object>> submissions,
                                                    List<Map<String, Object>> questions, int maxTextAnswers) {
        // ---- 按有效答卷加载作答项并按题目分组 ----
        Set<String> submissionIds = new LinkedHashSet<>();
        for (Map<String, Object> row : submissions) {
            String id = FileAccessService.text(row, "id");
            if (!id.isEmpty()) {
                submissionIds.add(id);
            }
        }
        Map<String, List<Map<String, Object>>> byQuestion = new TreeMap<>();
        Query itemQuery = Query.of(access.meta("disSurveyItem"));
        itemQuery.orderBy("id", false);
        for (Map<String, Object> item : access.rows(itemQuery)) {
            if (submissionIds.contains(FileAccessService.text(item, "submissionId"))) {
                byQuestion.computeIfAbsent(FileAccessService.text(item, "questionId"),
                    k -> new ArrayList<>()).add(item);
            }
        }
        // ---- 逐题汇总选项分布、主观文本与平均分 ----
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> question : questions) {
            String qid = FileAccessService.text(question, "id");
            String kind = FileAccessService.text(question, "kind");
            List<Map<String, Object>> items = byQuestion.getOrDefault(qid, List.of());
            List<Map<String, Object>> optionStats = new ArrayList<>();
            List<String> textAnswers = new ArrayList<>();
            if ("TEXT".equals(kind)) {
                for (Map<String, Object> item : items) {
                    String answer = FileAccessService.text(item, "textAnswer");
                    if (!answer.isEmpty() && textAnswers.size() < maxTextAnswers) {
                        textAnswers.add(answer);
                    }
                }
            } else {
                for (Map<String, Object> option : listOfMaps(question.get("options"))) {
                    String oid = FileAccessService.text(option, "id");
                    int count = 0;
                    for (Map<String, Object> item : items) {
                        for (String picked : FileAccessService.text(item, "selectedOptions").split(",", -1)) {
                            if (picked.trim().equals(oid)) {
                                count++;
                                break;
                            }
                        }
                    }
                    BigDecimal rate = items.isEmpty() ? BigDecimal.ZERO : FileAccessService.round(
                        BigDecimal.valueOf(count * 100L).divide(BigDecimal.valueOf(items.size()),
                            8, java.math.RoundingMode.HALF_UP), 1);
                    Map<String, Object> stat = new LinkedHashMap<>();
                    stat.put("id", oid);
                    stat.put("label", FileAccessService.text(option, "label"));
                    stat.put("score", decimal(option, "score"));
                    stat.put("count", count);
                    stat.put("rate", rate);
                    optionStats.add(stat);
                }
            }
            List<BigDecimal> scores = items.stream().map(item -> decimal(item, "score"))
                .filter(java.util.Objects::nonNull).toList();
            Map<String, Object> stat = new LinkedHashMap<>();
            stat.put("id", qid);
            stat.put("title", FileAccessService.text(question, "title"));
            stat.put("kind", kind);
            stat.put("answerCount", items.size());
            stat.put("avgScore", averageOf(scores));
            stat.put("optionStats", optionStats);
            stat.put("textAnswers", textAnswers);
            out.add(stat);
        }
        return out;
    }

    /** 取最近若干答卷并补全学生姓名。 */
    private List<Map<String, Object>> recentSubmissions(List<Map<String, Object>> submissions,
                                                        Map<String, String> students, int limit) {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> row : submissions) {
            if (out.size() >= limit) {
                break;
            }
            String sid = FileAccessService.text(row, "studentId");
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", FileAccessService.text(row, "id"));
            item.put("studentName", students.getOrDefault(sid, ""));
            item.put("teacherId", FileAccessService.text(row, "teacherId"));
            item.put("avgScore", decimal(row, "avgScore"));
            item.put("submittedAt", FileAccessService.text(row, "submittedAt"));
            out.add(item);
        }
        return out;
    }

    // ---- 纯工具 ----

    /** 将题目行转为对外视图，统一布尔默认值与整数字段。 */
    private static Map<String, Object> questionJson(Map<String, Object> row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("id", FileAccessService.text(row, "id"));
        out.put("title", FileAccessService.text(row, "title"));
        out.put("kind", FileAccessService.text(row, "kind"));
        out.put("required", FileAccessService.bool(row, "required", false));
        out.put("sortNo", FileAccessService.longOf(row, "sortNo", 0L));
        out.put("enabled", FileAccessService.bool(row, "enabled", true));
        out.put("createdAt", FileAccessService.text(row, "createdAt"));
        out.put("minLength", FileAccessService.longOf(row, "minLength", 0L));
        out.put("maxLength", FileAccessService.longOf(row, "maxLength", 0L));
        return out;
    }

    /** 解析选择题选项，主观题返回空列表，选择题要求 2 至 20 个选项且分值 0 至 10。 */
    private static List<Map<String, Object>> parseOptions(String kind, Object raw) {
        if ("TEXT".equals(kind)) {
            return List.of();
        }
        List<Map<String, Object>> array = listOfMaps(raw);
        if (array.size() < 2 || array.size() > FileAccessService.MAX_OPTIONS) {
            throw ApiError.badRequest("选择题需要配置 2 至 20 个选项");
        }
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> item : array) {
            String label = FileAccessService.text(item, "label");
            if (label.isEmpty() || label.codePointCount(0, label.length()) > FileAccessService.MAX_TEXT_LEN) {
                throw ApiError.badRequest("选项内容不能为空且最长 255 个字符");
            }
            BigDecimal score = FileAccessService.requireDecimal(item.get("score"), "选项分值");
            if (score.compareTo(BigDecimal.ZERO) < 0 || score.compareTo(BigDecimal.TEN) > 0) {
                throw ApiError.badRequest("选项分值需在 0 至 10 之间");
            }
            Map<String, Object> option = new LinkedHashMap<>();
            option.put("label", label);
            option.put("score", score.toPlainString());
            out.add(option);
        }
        return out;
    }

    /** 从对象列表安全提取字符串列表，去空白并去重前保留原始顺序。 */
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

    /** 读取小数字段，缺失或格式非法时返回 0。 */
    private static BigDecimal decimal(Map<String, Object> row, String key) {
        BigDecimal value = FileAccessService.decimal(row, key);
        return value == null ? BigDecimal.ZERO : value;
    }

    /** 计算平均分，无样本时返回 0。 */
    private static BigDecimal averageOf(List<BigDecimal> values) {
        return FileAccessService.average(values);
    }

    /** 校验管理端身份并要求达到管理员等级。 */
    private static void requireAdmin(PermissionSnapshot admin) {
        if (admin == null || admin.level() < com.rabbitc.ims.common.meta.ModelPermission.ADMIN) {
            throw ApiError.forbidden("没有管理调查问卷的权限");
        }
    }
}
