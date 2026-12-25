package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.ModelMeta;
import com.rabbitc.ims.common.meta.OperatorType;
import com.rabbitc.ims.common.util.Redact;
import com.rabbitc.ims.core.model.PageResult;
import com.rabbitc.ims.core.service.DissertationConfig.ScoreWindow;
import com.rabbitc.ims.db.query.Query;
import com.rabbitc.ims.security.DataScope;
import com.rabbitc.ims.security.PermissionSnapshot;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.TreeSet;

import static com.rabbitc.ims.core.service.DissertationSupport.*;

/**
 * 毕业论文全过程流程服务：状态机流转、届别归档锁定、成绩计算、师生分配与三端统计。
 *
 * <p>所有读写以 {@link com.rabbitc.ims.common.meta.ModelMeta} 中的编译期元数据为唯一表名/列名来源，
 * 查询条件与写入值一律参数绑定，用户归属与入口编号在服务端强制注入；
 * 过程提交、审核、成绩录入与配置变更均在短事务内完成并同步写入操作审计。
 * 通用分页、字段校验与通用数据入口由 {@link CrudService} 提供，本服务复用其注册表与执行器。
 */
@Service
public class DissertationService {

    /** 用户侧业务身份快照，由控制器从登录态转换后传入，禁止信任请求体中的身份字段。 */
    public record PortalIdentity(
            String id, String account, String name, String portal,
            String profileId, String departmentId, long tokenVersion
    ) {}

    /** 过程材料信息单下载结果：内容、文件类型与对外文件名。 */
    public record DownloadSheet(byte[] data, String contentType, String fileName) {}

    /** 通用增删改查服务，提供模型注册表与数据库执行器。 */
    private final CrudService crud;
    /** 数据库执行器，复用通用服务中的实例。 */
    private final DbExecutor db;

    /**
     * 装配毕业论文服务。
     *
     * @param crud 通用增删改查服务，须已登记全部示例系统元数据
     */
    public DissertationService(CrudService crud) {
        this.crud = crud;
        this.db = crud.db();
    }

    // ---- 配置与权重管理 ----

    /** 读取截止日期、评分权重、名额、评分窗口与按届别比例配置，未配置时使用默认值。 */
    public DissertationConfig getConfig() {
        Query query = Query.of(meta("sysSetting"))
                .whereValue("settingKey", OperatorType.STARTS_WITH, CONFIG_PREFIX);
        return DissertationConfig.fromSettings(rows("sysSetting", query), allRows("disStudent"));
    }

    /** 读取过程性评价评分窗口，供教师端与学生端使用。 */
    public Map<String, Object> scoreWindows() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("windows", configWindows(getConfig()));
        return out;
    }

    /** 保存管理员配置的截止日期、默认比例、名额与评分窗口，仅接受白名单键并写入审计。 */
    @Transactional
    public Map<String, Object> saveConfig(PermissionSnapshot admin, Map<String, Object> body, String ip) {
        requireAdmin(admin);
        Map<String, Object> input = body == null ? Map.of() : body;
        DissertationConfig current = getConfig();
        BigDecimal thesis = current.thesisWeight();
        BigDecimal defense = current.defenseWeight();
        BigDecimal exam = current.examWeight();
        Map<String, String> deadlines = new TreeMap<>(current.deadlines());
        Map<String, ScoreWindow> windows = new TreeMap<>(current.windows());
        Map<String, String> updates = new TreeMap<>();

        // ---- 白名单解析各配置项并检查格式与范围 ----
        for (Map.Entry<String, Object> entry : input.entrySet()) {
            String key = entry.getKey();
            Object value = entry.getValue();
            switch (key) {
                case "thesisWeight" -> {
                    BigDecimal v = boundedDecimal(value, "论文成绩权重", BigDecimal.ONE);
                    thesis = v;
                    updates.put("dis_thesis_weight", v.stripTrailingZeros().toPlainString());
                }
                case "defenseWeight" -> {
                    BigDecimal v = boundedDecimal(value, "答辩成绩权重", BigDecimal.ONE);
                    defense = v;
                    updates.put("dis_defense_weight", v.stripTrailingZeros().toPlainString());
                }
                case "examWeight" -> {
                    BigDecimal v = boundedDecimal(value, "考试标注成绩权重", BigDecimal.ONE);
                    exam = v;
                    updates.put("dis_exam_weight", v.stripTrailingZeros().toPlainString());
                }
                case "advisorCapacity" -> {
                    long v = parseCapacity(value, "默认指导名额");
                    updates.put("dis_advisor_capacity", String.valueOf(v));
                }
                case "defenseCapacity" -> {
                    long v = parseCapacity(value, "默认答辩名额");
                    updates.put("dis_defense_capacity", String.valueOf(v));
                }
                case "similarityThreshold" -> {
                    BigDecimal v = boundedDecimal(value, "查重阈值", new BigDecimal("100"));
                    updates.put("dis_similarity_threshold", v.stripTrailingZeros().toPlainString());
                }
                case "deadlines" -> {
                    Map<String, Object> map = asMap(value, "截止时间配置格式不正确");
                    for (Map.Entry<String, Object> item : map.entrySet()) {
                        String code = item.getKey();
                        requireStage(code);
                        String text = item.getValue() == null ? "" : String.valueOf(item.getValue()).trim();
                        if (text.isEmpty()) {
                            deadlines.remove(code);
                            updates.put("dis_deadline_" + code, "");
                            continue;
                        }
                        String formatted = formatDeadline(text);
                        if (formatted.isEmpty()) {
                            throw ApiError.badRequest("截止日期格式不正确，请使用年-月-日 时:分:秒");
                        }
                        deadlines.put(code, formatted);
                        updates.put("dis_deadline_" + code, formatted);
                    }
                }
                case "windows" -> {
                    Map<String, Object> map = asMap(value, "评分窗口配置格式不正确");
                    for (Map.Entry<String, Object> item : map.entrySet()) {
                        String code = item.getKey();
                        requireStage(code);
                        Object raw = item.getValue();
                        if (raw == null || (raw instanceof String s && s.isBlank())) {
                            windows.remove(code);
                            updates.put("dis_window_" + code, "");
                            continue;
                        }
                        Map<String, Object> obj = asMap(raw, "评分窗口需包含开始与结束时间");
                        String startAt = formatWindowTime(obj.get("startAt"));
                        String endAt = formatWindowTime(obj.get("endAt"));
                        if (!startAt.isEmpty() && !endAt.isEmpty() && startAt.compareTo(endAt) > 0) {
                            throw ApiError.badRequest("评分窗口开始时间不能晚于结束时间");
                        }
                        windows.put(code, new ScoreWindow(startAt, endAt));
                        updates.put("dis_window_" + code, startAt + "|" + endAt);
                    }
                }
                default -> throw ApiError.badRequest("配置项「" + truncate(key, 32) + "」不受支持");
            }
        }
        DissertationSupport.validateWeights(thesis, defense, exam);

        // ---- 事务内写入设置表并留审计 ----
        for (Map.Entry<String, String> entry : updates.entrySet()) {
            writeSetting(entry.getKey(), entry.getValue());
        }
        audit(admin, null, "修改", "毕业论文配置", null,
                "更新配置项 " + String.join("、", updates.keySet()), ip);
        return getConfig().toMap();
    }

    /** 保存指定届别的分数比例，要求三项权重在 0~1 且总和为 1；已结束届别拒绝修改。 */
    @Transactional
    public Map<String, Object> saveCohortWeights(PermissionSnapshot admin, Map<String, Object> body, String ip) {
        requireAdmin(admin);
        Map<String, Object> input = body == null ? Map.of() : body;
        if (!input.containsKey("cohort") || input.get("cohort") == null) {
            throw ApiError.badRequest("请选择要配置分数比例的届别");
        }
        long cohort = parseLong(input.get("cohort"), "届别");
        if (cohort < 2000 || cohort > 2100) {
            throw ApiError.badRequest("届别年份需在 2000 到 2100 之间");
        }
        List<Map<String, Object>> students = allRows("disStudent");
        DissertationSupport.LockState lock = cohortLockState((int) cohort, students);
        if (lock.locked()) {
            throw ApiError.badRequest(lock.reason());
        }
        DissertationConfig config = getConfig();
        DissertationConfig.CohortWeights current = config.weightsFor((int) cohort);
        BigDecimal thesis = input.containsKey("thesisWeight")
                ? parseDecimal(input.get("thesisWeight"), "论文成绩权重") : current.thesisWeight();
        BigDecimal defense = input.containsKey("defenseWeight")
                ? parseDecimal(input.get("defenseWeight"), "答辩成绩权重") : current.defenseWeight();
        BigDecimal exam = input.containsKey("examWeight")
                ? parseDecimal(input.get("examWeight"), "考试标注成绩权重") : current.examWeight();
        DissertationSupport.validateWeights(thesis, defense, exam);

        // ---- 事务内写入届别比例并留审计 ----
        String key = "dis_cohort_weights_" + cohort;
        String value = thesis.stripTrailingZeros().toPlainString() + "|"
                + defense.stripTrailingZeros().toPlainString() + "|"
                + exam.stripTrailingZeros().toPlainString();
        writeSetting(key, value);
        audit(admin, null, "修改", "毕业论文配置", null,
                "设置 " + cohort + "届分数比例：论文 " + thesis + "、答辩 " + defense + "、考试 " + exam, ip);
        return getConfig().toMap();
    }

    // ---- 学生端接口 ----

    /** 学生端查询本人论文、指导教师与当前过程节点，按档案编号强制归属。 */
    public Map<String, Object> studentPaper(PortalIdentity user) {
        requirePortal(user, "student");
        Map<String, Object> student = studentProfile(user.profileId());
        Map<String, Object> paper = ownStudentPaper(user.profileId());
        String teacherId = textOf(paper, "teacherId");
        Map<String, Object> teacher = teacherId.isEmpty() ? null : byId("disTeacher", teacherId);
        Map<String, Object> teacherView = teacher == null ? null : Map.of(
                "id", textOf(teacher, "id"),
                "name", textOf(teacher, "name"),
                "teacherNo", textOf(teacher, "teacherNo"),
                "post", textOf(teacher, "post")
        );
        String stageCode = textOf(paper, "currentStage");
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paper", paper);
        Map<String, Object> studentView = new LinkedHashMap<>();
        studentView.put("id", textOf(student, "id"));
        studentView.put("name", textOf(student, "name"));
        studentView.put("studentNo", textOf(student, "studentNo"));
        studentView.put("cohort", intOf(student, "cohort"));
        studentView.put("status", textOf(student, "status"));
        studentView.put("classId", textOf(student, "classId"));
        out.put("student", studentView);
        out.put("teacher", teacherView);
        out.put("currentStage", stageCode);
        out.put("currentStageName", stageName(stageCode));
        out.put("stages", STAGES);
        return out;
    }

    /** 学生端查询本人过程节点与版本历史，按档案编号强制归属。 */
    public Map<String, Object> studentProgress(PortalIdentity user) {
        requirePortal(user, "student");
        Map<String, Object> paper = ownStudentPaper(user.profileId());
        List<Map<String, Object>> rows = progressRows(textOf(paper, "id"));
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paperId", textOf(paper, "id"));
        out.put("currentStage", textOf(paper, "currentStage"));
        out.put("currentStageName", stageName(textOf(paper, "currentStage")));
        out.put("rows", rows);
        out.put("total", rows.size());
        return out;
    }

    /** 学生端查询本人成绩、评分窗口与所在届别的分数比例，按档案编号强制归属。 */
    public Map<String, Object> studentScore(PortalIdentity user) {
        requirePortal(user, "student");
        Map<String, Object> paper = ownStudentPaper(user.profileId());
        Map<String, Object> score = scoreByPaper(textOf(paper, "id"));
        DissertationConfig config = getConfig();
        int cohort = paperCohort(paper, user.profileId());
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paperId", textOf(paper, "id"));
        out.put("title", textOf(paper, "title"));
        out.put("score", score);
        out.put("windows", configWindows(config));
        out.put("cohort", cohort);
        out.put("weights", config.weightsFor(cohort).toMap());
        return out;
    }

    /** 学生或指导教师提交过程节点材料，校验身份归属、状态机顺序、届别归档与截止时间。 */
    @Transactional
    public Map<String, Object> submitStage(PortalIdentity user, String portal,
                                           Map<String, Object> body, String ip) {
        requirePortal(user, portal);
        checkPortalStatus(user, portal);
        Map<String, Object> input = body == null ? Map.of() : body;
        boolean studentSubmit = "student".equals(portal);

        // ---- 身份、论文归属与提交入口校验 ----
        String paperId = cleanText(String.valueOf(input.getOrDefault("paperId", "")), 255);
        if (paperId.isEmpty() && studentSubmit) {
            paperId = textOf(ownStudentPaper(user.profileId()), "id");
        }
        if (paperId.isEmpty()) {
            throw ApiError.badRequest("请选择要提交的论文");
        }
        Map<String, Object> paper = paperById(paperId);
        if (!canAccessPaper(user, portal, paper)) {
            throw ApiError.notFound("论文不存在或无权操作");
        }
        DissertationSupport.LockState lock = cohortClosed(paperCohort(paper, ""), allRows("disStudent"));
        if (lock.locked()) {
            throw ApiError.badRequest(lock.reason() + "，不能提交过程材料");
        }

        // ---- 状态机顺序、重复提交与截止时间校验 ----
        String code = cleanText(String.valueOf(input.getOrDefault("stageCode", "")), 64);
        int index = stageIndex(code);
        if (index < 0) {
            throw ApiError.badRequest("过程节点不存在");
        }
        Set<String> allowed = studentSubmit ? STUDENT_STAGES : TEACHER_STAGES;
        if (!allowed.contains(code)) {
            throw ApiError.badRequest("当前身份不能提交该过程节点");
        }
        long targetStep = index + 1L;
        List<Map<String, Object>> progress = progressRows(paperId);
        long approvedStep = 0;
        for (Map<String, Object> row : progress) {
            if (STATUS_APPROVED.equals(textOf(row, "status"))) {
                approvedStep = Math.max(approvedStep, intOf(row, "stepNo"));
            }
        }
        if (targetStep > approvedStep + 1) {
            throw ApiError.badRequest("请先完成前序过程节点");
        }
        if (targetStep <= approvedStep) {
            boolean resubmittable = false;
            for (Map<String, Object> row : progress) {
                if (intOf(row, "stepNo") == targetStep
                        && (STATUS_REJECTED.equals(textOf(row, "status"))
                        || STATUS_ROLLED_BACK.equals(textOf(row, "status")))) {
                    resubmittable = true;
                    break;
                }
            }
            if (!resubmittable) {
                throw ApiError.badRequest("该过程节点已完成，无需重复提交");
            }
        } else {
            for (Map<String, Object> row : progress) {
                if (intOf(row, "stepNo") == targetStep
                        && (STATUS_SUBMITTED.equals(textOf(row, "status"))
                        || STATUS_PENDING.equals(textOf(row, "status")))) {
                    throw ApiError.badRequest("该过程节点已提交，请等待审核结果");
                }
            }
        }
        checkDeadline(code);

        // ---- 事务内写入过程版本并同步论文当前阶段 ----
        String version = nextVersion(progress, targetStep);
        String stamp = nowText();
        String comment = cleanText(asText(input.get("comment")), 500);
        String attachment = cleanText(asText(input.get("attachmentName")), 255);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("paperId", paperId);
        row.put("stepNo", targetStep);
        row.put("stageCode", code);
        row.put("stageName", stageName(code));
        row.put("status", STATUS_SUBMITTED);
        row.put("submitterId", user.profileId());
        row.put("submittedAt", stamp);
        row.put("version", version);
        if (!comment.isEmpty()) {
            row.put("comment", comment);
        }
        if (!attachment.isEmpty()) {
            row.put("attachmentName", attachment);
        }
        db.insert(meta("disProgress"), row);
        db.update(meta("disPaper"), paperId, Map.of("currentStage", code));
        String detail = attachment.isEmpty()
                ? stageName(code) + "（第 " + version + " 版）"
                : stageName(code) + "（第 " + version + " 版），材料：" + attachment;
        audit(null, user, "提交过程材料", "毕业论文过程", paperId, detail, ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paperId", paperId);
        out.put("stageCode", code);
        out.put("stageName", stageName(code));
        out.put("stepNo", targetStep);
        out.put("status", STATUS_SUBMITTED);
        out.put("version", version);
        out.put("submittedAt", stamp);
        out.put("currentStage", code);
        return out;
    }

    /** 下载过程节点材料信息单：按入口与论文归属核对后生成可打开的材料文档。 */
    public DownloadSheet downloadProgressMaterial(PortalIdentity user, String portal, String progressId) {
        requirePortal(user, portal);
        Map<String, Object> row = byId("disProgress", progressId);
        if (row == null) {
            throw ApiError.notFound("过程记录不存在");
        }
        Map<String, Object> paper = paperById(textOf(row, "paperId"));
        if (!canAccessPaper(user, portal, paper)) {
            throw ApiError.notFound("过程记录不存在或无权查看");
        }
        String name = textOf(row, "attachmentName");
        if (name.isEmpty()) {
            throw ApiError.notFound("该节点暂无材料");
        }
        List<String[]> lines = List.of(
                new String[]{"论文题目", textOf(paper, "title")},
                new String[]{"提交节点", textOf(row, "stageName")},
                new String[]{"材料名称", name},
                new String[]{"节点状态", textOf(row, "status")},
                new String[]{"提交时间", textOf(row, "submittedAt")},
                new String[]{"审核意见", textOf(row, "comment")}
        );
        String stem = name.toLowerCase(java.util.Locale.ROOT).endsWith(".pdf")
                ? name.substring(0, name.length() - 4) : name;
        return new DownloadSheet(renderMaterialPdf("论文过程材料信息单", lines),
                "application/pdf", "材料信息_" + stem + ".pdf");
    }

    // ---- 教师端接口 ----

    /** 教师端查询本人所带学生论文列表，支持届别、院系、阶段与关键字筛选。 */
    public Map<String, Object> teacherPapers(PortalIdentity user, Map<String, String> params) {
        requirePortal(user, "teacher");
        Map<String, Object> teacher = teacherProfile(user.profileId());
        List<String> owned = ownedPaperIds(user, "teacher");
        if (owned.isEmpty()) {
            return pageEmpty(params);
        }
        Query query = Query.of(meta("disPaper")).inValues("id", owned);
        Integer cohort = paramInt(params, "cohort");
        if (cohort != null) {
            query.whereEq("cohort", cohort);
        }
        String dept = paramText(params, "departmentId");
        if (dept != null) {
            query.whereEq("departmentId", dept);
        }
        String stage = paramText(params, "stage");
        if (stage != null) {
            query.whereEq("currentStage", stage);
        }
        String keyword = paramText(params, "keyword");
        if (keyword != null) {
            query.whereValue("title", OperatorType.LIKE, keyword);
        }
        query.orderBy("cohort", true);
        query.orderBy("id", false);
        long[] paging = paging(params);
        PageResult result = db.page(query, paging[0], paging[1]);
        List<Map<String, Object>> students = allRows("disStudent");
        ModelMeta paperMeta = meta("disPaper");
        List<Map<String, Object>> businessRows = result.rows().stream()
                .map(raw -> db.toBusinessRow(paperMeta, raw)).toList();
        List<Map<String, Object>> enriched = enrichPapers(businessRows, students);
        Map<String, Object> out = new LinkedHashMap<>(pageJson(result));
        out.put("rows", enriched);
        out.put("teacherStatus", textOf(teacher, "status"));
        return out;
    }

    /** 教师端查询所带学生某篇论文的过程节点，跨归属一律按不存在处理。 */
    public Map<String, Object> teacherPaperProgress(PortalIdentity user, String paperId) {
        requirePortal(user, "teacher");
        Map<String, Object> paper = paperById(paperId);
        if (!canAccessPaper(user, "teacher", paper)) {
            throw ApiError.notFound("论文不存在或无权查看");
        }
        List<Map<String, Object>> rows = progressRows(paperId);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paperId", paperId);
        out.put("title", textOf(paper, "title"));
        out.put("studentId", textOf(paper, "studentId"));
        out.put("currentStage", textOf(paper, "currentStage"));
        out.put("currentStageName", stageName(textOf(paper, "currentStage")));
        out.put("rows", rows);
        out.put("total", rows.size());
        return out;
    }

    /** 指导教师审核所带学生的过程节点，支持通过、驳回重提与回退，路径论文编号覆盖请求体。 */
    @Transactional
    public Map<String, Object> reviewStage(PortalIdentity user, Map<String, Object> body,
                                           String paperIdFromPath, String ip) {
        requirePortal(user, "teacher");
        checkPortalStatus(user, "teacher");
        Map<String, Object> input = body == null ? Map.of() : body;

        // ---- 审核决定与意见校验 ----
        String decision = switch (asText(input.get("decision")).trim().toUpperCase(java.util.Locale.ROOT)) {
            case "APPROVE", "APPROVED", "通过" -> STATUS_APPROVED;
            case "REJECT", "REJECTED", "驳回" -> STATUS_REJECTED;
            case "ROLLBACK", "ROLLED_BACK", "回退" -> STATUS_ROLLED_BACK;
            default -> throw ApiError.badRequest("审核决定只能是通过、驳回或回退");
        };
        String comment = cleanText(asText(input.get("comment")), 500);
        if (!STATUS_APPROVED.equals(decision) && comment.isEmpty()) {
            throw ApiError.badRequest("驳回或回退时请填写审核意见");
        }

        // ---- 定位待审核节点并检查届别归档锁定 ----
        String paperId = paperIdFromPath == null ? "" : paperIdFromPath.trim();
        Map<String, Object> paper = paperById(paperId);
        if (!canAccessPaper(user, "teacher", paper)) {
            throw ApiError.notFound("论文不存在或无权审核");
        }
        DissertationSupport.LockState lock = cohortClosed(paperCohort(paper, ""), allRows("disStudent"));
        if (lock.locked()) {
            throw ApiError.badRequest(lock.reason() + "，不能审核过程材料");
        }
        String wantedStage = cleanText(asText(input.get("stageCode")), 64);
        List<Map<String, Object>> progress = progressRows(paperId);
        Map<String, Object> pending = null;
        for (int i = progress.size() - 1; i >= 0; i--) {
            Map<String, Object> row = progress.get(i);
            String status = textOf(row, "status");
            boolean isPending = STATUS_SUBMITTED.equals(status) || STATUS_PENDING.equals(status);
            if (isPending && (wantedStage.isEmpty() || wantedStage.equals(textOf(row, "stageCode")))) {
                pending = row;
                break;
            }
        }
        if (pending == null) {
            throw ApiError.badRequest("没有待审核的过程材料");
        }
        long stepNo = intOf(pending, "stepNo");
        String stageCode = textOf(pending, "stageCode");
        String stamp = nowText();
        Map<String, Object> patch = new LinkedHashMap<>();
        patch.put("status", decision);
        patch.put("reviewedAt", stamp);
        patch.put("reviewerId", user.profileId());
        if (!comment.isEmpty()) {
            patch.put("comment", comment);
        }
        String currentStage = stageCode;
        if (STATUS_ROLLED_BACK.equals(decision)) {
            Object rawTarget = input.get("targetStep");
            long target = rawTarget == null ? stepNo - 1 : parseLong(rawTarget, "回退目标节点");
            if (target < 1 || target >= stepNo) {
                throw ApiError.badRequest("回退的目标节点不在允许范围内");
            }
            currentStage = stages().get((int) target - 1).code();
        }

        // ---- 事务内更新审核状态并留审计 ----
        String progressId = textOf(pending, "id");
        db.update(meta("disProgress"), progressId, patch);
        db.update(meta("disPaper"), paperId, Map.of("currentStage", currentStage));
        String action = switch (decision) {
            case STATUS_APPROVED -> "审核通过过程材料";
            case STATUS_REJECTED -> "驳回过程材料";
            default -> "回退过程节点";
        };
        audit(null, user, action, "毕业论文过程", paperId,
                stageName(stageCode) + "：" + comment, ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paperId", paperId);
        out.put("progressId", progressId);
        out.put("stageCode", stageCode);
        out.put("stageName", stageName(stageCode));
        out.put("decision", decision);
        out.put("status", decision);
        out.put("currentStage", currentStage);
        out.put("reviewedAt", stamp);
        out.put("comment", comment);
        return out;
    }

    /** 录入论文成绩：按所在届别比例计算总评与等级，校验归属、分值范围与评分窗口。 */
    @Transactional
    public Map<String, Object> saveScore(PortalIdentity user, Map<String, Object> body, String ip) {
        requirePortal(user, "teacher");
        checkPortalStatus(user, "teacher");
        Map<String, Object> input = body == null ? Map.of() : body;
        String paperId = cleanText(asText(input.get("paperId")), 255);
        Map<String, Object> paper = paperById(paperId);
        if (!canAccessPaper(user, "teacher", paper)) {
            throw ApiError.notFound("论文不存在或无权评定成绩");
        }
        BigDecimal thesis = parseDecimal(input.get("thesisScore"), "论文成绩");
        BigDecimal defense = parseDecimal(input.get("defenseScore"), "答辩成绩");
        checkScoreRange(thesis, "论文成绩");
        checkScoreRange(defense, "答辩成绩");
        BigDecimal proposal = optionalScore(input.get("proposalScore"), "开题评分");
        BigDecimal midterm = optionalScore(input.get("midtermScore"), "中期评分");
        DissertationConfig config = getConfig();
        if (proposal != null) {
            config.checkScoreWindow("PROPOSAL_REVIEW", stageLabel("PROPOSAL_REVIEW"));
        }
        if (midterm != null) {
            config.checkScoreWindow("MIDTERM_SUBMIT", stageLabel("MIDTERM_SUBMIT"));
        }
        config.checkScoreWindow("ADVISOR_REVIEW", stageLabel("ADVISOR_REVIEW"));
        config.checkScoreWindow("DEFENSE", stageLabel("DEFENSE"));

        Map<String, Object> existing = scoreByPaper(paperId);
        BigDecimal examScore = decimalOf(existing, "examScore");
        DissertationConfig.CohortWeights weights = config.weightsFor(paperCohort(paper, ""));
        BigDecimal comprehensive = comprehensiveScore(thesis, defense, examScore,
                weights.thesisWeight(), weights.defenseWeight(), weights.examWeight());
        String grade = gradeOf(comprehensive);
        String stamp = nowText();
        String comment = cleanText(asText(input.get("comment")), 500);

        // ---- 同值重复提交幂等返回 ----
        boolean same = existing != null
                && decimalOf(existing, "thesisScore") != null
                && decimalOf(existing, "thesisScore").compareTo(thesis) == 0
                && decimalOf(existing, "defenseScore") != null
                && decimalOf(existing, "defenseScore").compareTo(defense) == 0
                && decimalOf(existing, "comprehensiveScore") != null
                && decimalOf(existing, "comprehensiveScore").compareTo(comprehensive) == 0;
        if (same) {
            return Map.of("score", existing, "idempotent", true);
        }

        // ---- 事务内写入成绩并留审计 ----
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("thesisScore", thesis.stripTrailingZeros().toPlainString());
        row.put("defenseScore", defense.stripTrailingZeros().toPlainString());
        row.put("comprehensiveScore", comprehensive.toPlainString());
        row.put("grade", grade);
        row.put("status", "FINAL");
        row.put("scoredBy", user.profileId());
        row.put("scoredAt", stamp);
        // 未开始的过程性评价项写 0，不使用空值，避免下游统计出现空值判断。
        row.put("proposalScore", (proposal == null ? BigDecimal.ZERO : proposal).stripTrailingZeros().toPlainString());
        row.put("midtermScore", (midterm == null ? BigDecimal.ZERO : midterm).stripTrailingZeros().toPlainString());
        String saved;
        String existingId = existing == null ? "" : textOf(existing, "id");
        if (!existingId.isEmpty()) {
            db.update(meta("disScore"), existingId, row);
            saved = existingId;
        } else {
            row.put("paperId", paperId);
            row.put("examScore", (examScore == null ? BigDecimal.ZERO : examScore).stripTrailingZeros().toPlainString());
            saved = Redact.uuidV4();
            row.put("id", saved);
            db.insert(meta("disScore"), row);
        }
        audit(null, user, "录入论文成绩", "毕业论文成绩", paperId,
                "论文 " + thesis + " 分、答辩 " + defense + " 分、总评 " + comprehensive
                        + " 分、等级 " + grade + " " + comment, ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("score", byId("disScore", saved));
        out.put("idempotent", false);
        return out;
    }

    // ---- 管理端：统计与字典 ----

    /** 管理端进度与成绩分布统计，按届别、院系、学籍状态与阶段过滤。 */
    public Map<String, Object> adminStats(PermissionSnapshot admin, Map<String, String> params) {
        requireAdmin(admin);
        String deptScope = adminScope(admin);
        Integer cohort = paramInt(params, "cohort");
        String stage = paramText(params, "stage");
        String status = paramText(params, "status");
        List<Map<String, Object>> papers = papersInScope(deptScope, cohort, stage, null);
        List<Map<String, Object>> students = allRows("disStudent");
        Map<String, Map<String, Long>> statusByCohort = new TreeMap<>();
        for (Map<String, Object> row : students) {
            String key = String.valueOf(cohortOfStudent(row));
            String st = textOf(row, "status");
            statusByCohort.computeIfAbsent(key, k -> new TreeMap<>()).merge(st, 1L, Long::sum);
        }
        Map<String, Map<String, Object>> studentMap = new LinkedHashMap<>();
        for (Map<String, Object> row : students) {
            studentMap.put(textOf(row, "id"), row);
        }
        Map<String, String> deptNames = new LinkedHashMap<>();
        for (Map<String, Object> row : allRows("disDepartment")) {
            deptNames.put(textOf(row, "id"), textOf(row, "name"));
        }
        Map<String, Map<String, Object>> scoreMap = new LinkedHashMap<>();
        for (Map<String, Object> row : allRows("disScore")) {
            scoreMap.put(textOf(row, "paperId"), row);
        }

        // ---- 按阶段、院系与学籍状态聚合 ----
        Map<String, Long> byStage = new LinkedHashMap<>();
        for (Stage item : stages()) {
            byStage.put(item.code(), 0L);
        }
        Map<String, Long> byDepartment = new TreeMap<>();
        Map<String, Long> byStatus = new TreeMap<>();
        List<Map<String, Object>> visible = new ArrayList<>();
        for (Map<String, Object> paper : papers) {
            Map<String, Object> student = studentMap.get(textOf(paper, "studentId"));
            String studentStatus = student == null ? "" : textOf(student, "status");
            if (status != null && !status.equals(studentStatus)) {
                continue;
            }
            String stageCode = textOf(paper, "currentStage");
            byStage.merge(stageCode, 1L, Long::sum);
            byDepartment.merge(textOf(paper, "departmentId"), 1L, Long::sum);
            byStatus.merge(studentStatus, 1L, Long::sum);
            visible.add(paper);
        }

        // ---- 成绩分布与逾期材料统计 ----
        BigDecimal totalScore = BigDecimal.ZERO;
        long scoreCount = 0;
        long inRange = 0;
        long excellent = 0;
        Map<String, Long> bands = new LinkedHashMap<>();
        for (String label : List.of("不及格", "及格", "中等", "良好", "优秀")) {
            bands.put(label, 0L);
        }
        for (Map<String, Object> paper : visible) {
            Map<String, Object> score = scoreMap.get(textOf(paper, "id"));
            if (score == null) {
                continue;
            }
            BigDecimal value = decimalOf(score, "comprehensiveScore");
            if (value == null || "PENDING".equals(textOf(score, "status"))) {
                continue;
            }
            scoreCount++;
            totalScore = totalScore.add(value);
            if (value.compareTo(new BigDecimal("60")) >= 0 && value.compareTo(new BigDecimal("90")) <= 0) {
                inRange++;
            }
            if (value.compareTo(new BigDecimal("90")) >= 0) {
                excellent++;
            }
            bands.merge(gradeOf(value), 1L, Long::sum);
        }
        BigDecimal average = scoreCount == 0 ? BigDecimal.ZERO
                : totalScore.divide(BigDecimal.valueOf(scoreCount), 2, java.math.RoundingMode.HALF_UP);

        // ---- 组装统计响应 ----
        List<Map<String, Object>> byStageRows = new ArrayList<>();
        for (Stage item : stages()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("stageCode", item.code());
            row.put("stageName", item.name());
            row.put("count", byStage.getOrDefault(item.code(), 0L));
            byStageRows.add(row);
        }
        List<Map<String, Object>> byDepartmentRows = new ArrayList<>();
        for (Map.Entry<String, Long> entry : byDepartment.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("departmentId", entry.getKey());
            row.put("departmentName", deptNames.getOrDefault(entry.getKey(), ""));
            row.put("count", entry.getValue());
            byDepartmentRows.add(row);
        }
        List<Map<String, Object>> distribution = new ArrayList<>();
        for (Map.Entry<String, Long> entry : bands.entrySet()) {
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("grade", entry.getKey());
            row.put("count", entry.getValue());
            row.put("ratio", ratio(entry.getValue(), scoreCount).toPlainString());
            distribution.add(row);
        }
        Map<String, Object> scoreStats = new LinkedHashMap<>();
        scoreStats.put("count", scoreCount);
        scoreStats.put("average", average.toPlainString());
        scoreStats.put("range60to90", inRange);
        scoreStats.put("range60to90Ratio", ratio(inRange, scoreCount).toPlainString());
        scoreStats.put("excellent", excellent);
        scoreStats.put("excellentRatio", ratio(excellent, scoreCount).toPlainString());
        scoreStats.put("distribution", distribution);

        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cohort", cohort);
        out.put("departmentScope", deptScope);
        out.put("total", visible.size());
        out.put("byStage", byStageRows);
        out.put("byDepartment", byDepartmentRows);
        out.put("byStatus", byStatus);
        out.put("studentStatusByCohort", statusByCohort);
        out.put("score", scoreStats);
        out.put("overdue", overduePapers(visible, studentMap));
        return out;
    }

    /** 管理端论文列表，支持届别、院系、学籍状态、阶段、关键字与白名单排序。 */
    public Map<String, Object> adminPapers(PermissionSnapshot admin, Map<String, String> params) {
        requireAdmin(admin);
        String deptScope = adminScope(admin);
        Integer cohort = paramInt(params, "cohort");
        String stage = paramText(params, "stage");
        String status = paramText(params, "status");
        String keyword = paramText(params, "keyword");
        List<Map<String, Object>> papers = papersInScope(deptScope, cohort, stage, keyword);
        if (status != null) {
            Set<String> allowed = new LinkedHashSet<>();
            for (Map<String, Object> row : allRows("disStudent")) {
                if (status.equals(textOf(row, "status"))) {
                    allowed.add(textOf(row, "id"));
                }
            }
            papers = papers.stream().filter(r -> allowed.contains(textOf(r, "studentId"))).toList();
        }
        String sortField = whitelist(params.get("sort"), Set.of("cohort", "currentStage", "title", "id"), "cohort");
        boolean desc = !"asc".equalsIgnoreCase(params.getOrDefault("order", "desc"));
        Comparator<Map<String, Object>> comparator = switch (sortField) {
            case "cohort" -> Comparator.comparingLong(r -> intOf(r, "cohort"));
            case "currentStage" -> Comparator.comparing(r -> textOf(r, "currentStage"));
            case "title" -> Comparator.comparing(r -> textOf(r, "title"));
            default -> Comparator.comparing(r -> textOf(r, "id"));
        };
        if (desc) {
            comparator = comparator.reversed();
        }
        List<Map<String, Object>> sorted = new ArrayList<>(papers);
        sorted.sort(comparator);
        long[] paging = paging(params);
        long total = sorted.size();
        int start = (int) Math.min((paging[0] - 1) * paging[1], total);
        int end = (int) Math.min(start + paging[1], total);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rows", enrichPapers(sorted.subList(start, end), allRows("disStudent")));
        out.put("total", total);
        out.put("page", paging[0]);
        out.put("size", paging[1]);
        out.put("pages", total == 0 ? 0 : (total + paging[1] - 1) / paging[1]);
        return out;
    }

    /** 管理端院系字典，按管理员数据范围强制收敛。 */
    public Map<String, Object> adminDepartments(PermissionSnapshot admin, Map<String, String> params) {
        requireAdmin(admin);
        Query query = Query.of(meta("disDepartment"));
        String dept = adminScope(admin);
        if (dept != null) {
            if (dept.isEmpty()) {
                return pageEmpty(params);
            }
            query.whereEq("id", dept);
        }
        String keyword = paramText(params, "keyword");
        if (keyword != null) {
            query.whereValue("name", OperatorType.LIKE, keyword);
        }
        query.orderBy("name", false);
        return dictionaryPage("disDepartment", query, params);
    }

    /** 管理端班级字典，按管理员所属院系收敛。 */
    public Map<String, Object> adminClasses(PermissionSnapshot admin, Map<String, String> params) {
        requireAdmin(admin);
        Query query = Query.of(meta("disClass"));
        String dept = adminScope(admin);
        if (dept != null) {
            List<String> professionIds = professionIdsOf(dept);
            if (professionIds.isEmpty()) {
                return pageEmpty(params);
            }
            query.inValues("professionId", professionIds);
        }
        String keyword = paramText(params, "keyword");
        if (keyword != null) {
            query.whereValue("name", OperatorType.LIKE, keyword);
        }
        Integer grade = paramInt(params, "grade");
        if (grade != null) {
            query.whereEq("grade", grade);
        }
        Integer cohort = paramInt(params, "cohort");
        if (cohort != null) {
            query.whereEq("cohort", cohort);
        }
        Integer duration = paramInt(params, "durationYears");
        if (duration != null) {
            query.whereEq("durationYears", duration);
        }
        String departmentId = paramText(params, "departmentId");
        if (departmentId != null) {
            query.whereEq("departmentId", departmentId);
        }
        query.orderBy("name", false);
        return dictionaryPage("disClass", query, params);
    }

    /** 管理端研究方向字典，全院共用的公开字典。 */
    public Map<String, Object> adminDirections(PermissionSnapshot admin, Map<String, String> params) {
        requireAdmin(admin);
        Query query = Query.of(meta("disDirection"));
        String keyword = paramText(params, "keyword");
        if (keyword != null) {
            query.whereValue("name", OperatorType.LIKE, keyword);
        }
        query.orderBy("name", false);
        return dictionaryPage("disDirection", query, params);
    }

    /** 管理端指导教师档案，按本院系关联的师生关系收敛。 */
    public Map<String, Object> adminTeachers(PermissionSnapshot admin, Map<String, String> params) {
        requireAdmin(admin);
        Query query = Query.of(meta("disTeacher"));
        String dept = adminScope(admin);
        if (dept != null) {
            List<String> ids = visibleTeacherIds(dept);
            if (ids.isEmpty()) {
                return pageEmpty(params);
            }
            query.inValues("id", ids);
        }
        String keyword = paramText(params, "keyword");
        if (keyword != null) {
            query.whereValue("name", OperatorType.LIKE, keyword);
        }
        String status = paramText(params, "status");
        if (status != null) {
            query.whereEq("status", status);
        }
        query.orderBy("teacherNo", false);
        return dictionaryPage("disTeacher", query, params);
    }

    /** 管理端毕业学生档案，按本院系班级收敛并可按届别、学籍状态筛选。 */
    public Map<String, Object> adminStudents(PermissionSnapshot admin, Map<String, String> params) {
        requireAdmin(admin);
        Query query = Query.of(meta("disStudent"));
        String dept = adminScope(admin);
        if (dept != null) {
            List<String> classIds = classIdsOf(dept);
            if (classIds.isEmpty()) {
                return pageEmpty(params);
            }
            query.inValues("classId", classIds);
        }
        Integer cohort = paramInt(params, "cohort");
        if (cohort != null) {
            query.whereEq("cohort", cohort);
        }
        String status = paramText(params, "status");
        if (status != null) {
            query.whereEq("status", status);
        }
        String keyword = paramText(params, "keyword");
        if (keyword != null) {
            query.whereValue("studentNo", OperatorType.LIKE, keyword);
        }
        query.orderBy("studentNo", false);
        return dictionaryPage("disStudent", query, params);
    }

    /** 管理员批量设置学生学籍状态；休学、退学等特殊状态受保护自动跳过。 */
    @Transactional
    public Map<String, Object> adminBatchStudentStatus(PermissionSnapshot admin,
                                                       Map<String, Object> body, String ip) {
        requireAdmin(admin);
        Map<String, Object> input = body == null ? Map.of() : body;
        List<String> allowed = List.of("STUDYING", "GRADUATED", "SUSPENDED", "WITHDRAWN");
        List<String> protectedStatus = List.of("SUSPENDED", "WITHDRAWN");
        String target = asText(input.get("status")).trim();
        if (!allowed.contains(target)) {
            throw ApiError.badRequest("学籍状态不受支持");
        }
        Long cohort = input.get("cohort") == null ? null : parseLong(input.get("cohort"), "届别");
        String departmentId = cleanText(asText(input.get("departmentId")), 255);
        String classId = cleanText(asText(input.get("classId")), 255);
        if (cohort == null && departmentId.isEmpty() && classId.isEmpty()) {
            throw ApiError.badRequest("请至少指定届别、院系或班级");
        }

        // ---- 管理员院系范围收敛与候选学生查询 ----
        Query query = Query.of(meta("disStudent"));
        if (cohort != null) {
            query.whereEq("cohort", cohort.intValue());
        }
        if (!classId.isEmpty()) {
            query.whereEq("classId", classId);
        }
        String scope = adminScope(admin);
        List<String> allowedClasses = scope == null ? null : classIdsOf(scope);
        List<String> scopedClasses;
        if (!departmentId.isEmpty()) {
            List<String> deptClasses = classIdsOf(departmentId);
            scopedClasses = allowedClasses == null ? deptClasses
                    : deptClasses.stream().filter(allowedClasses::contains).toList();
        } else {
            scopedClasses = allowedClasses == null ? new ArrayList<>() : new ArrayList<>(allowedClasses);
        }
        if (!classId.isEmpty()) {
            if (!scopedClasses.isEmpty() && !scopedClasses.contains(classId)) {
                return Map.of("updated", 0, "skipped", 0, "status", target,
                        "cohort", cohort == null ? "" : cohort);
            }
            scopedClasses = List.of(classId);
        }
        if (!scopedClasses.isEmpty()) {
            query.inValues("classId", scopedClasses);
        }
        query.limit = (long) MAX_SCAN;
        List<Map<String, Object>> rows = rows("disStudent", query);

        // ---- 事务内同步学生档案与登录账号状态 ----
        long updated = 0;
        long skipped = 0;
        for (Map<String, Object> row : rows) {
            String current = textOf(row, "status");
            if (protectedStatus.contains(current) || current.equals(target)) {
                skipped++;
                continue;
            }
            String id = textOf(row, "id");
            db.update(meta("disStudent"), id, Map.of("status", target));
            Query accountQuery = Query.of(meta("sysPortalUser")).whereEq("profileId", id);
            accountQuery.limit = 1L;
            for (Map<String, Object> account : rows("sysPortalUser", accountQuery)) {
                db.update(meta("sysPortalUser"), textOf(account, "id"), Map.of("status", target));
            }
            updated++;
        }
        String scopeText = cohort != null ? cohort + "届"
                : (!classId.isEmpty() ? classId : (!departmentId.isEmpty() ? departmentId : "指定范围"));
        audit(admin, null, "批量设置", "学生学籍状态", null,
                "将" + scopeText + "学生状态批量设为" + target + "，跳过特殊状态 " + skipped + " 人", ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("updated", updated);
        out.put("skipped", skipped);
        out.put("status", target);
        out.put("cohort", cohort);
        return out;
    }

    // ---- 管理端：师生分配 ----

    /** 管理员读取按届别/院系筛选的师生分配概况、教师名额与意向教师满额提示。 */
    public Map<String, Object> adminAssignmentOverview(PermissionSnapshot admin, Map<String, String> params) {
        requireAdmin(admin);
        Long cohort = null;
        Integer rawCohort = paramInt(params, "cohort");
        if (rawCohort != null) {
            cohort = rawCohort.longValue();
        }
        String departmentId = paramText(params, "departmentId");
        boolean onlyUnassigned = "1".equals(params.get("onlyUnassigned"))
                || "true".equalsIgnoreCase(params.get("onlyUnassigned"))
                || "yes".equalsIgnoreCase(params.get("onlyUnassigned"));

        // ---- 加载档案并统计教师指导/答辩名额 ----
        DissertationConfig config = getConfig();
        int defaultAdvisor = config.advisorCapacity();
        int defaultDefense = config.defenseCapacity();
        List<Map<String, Object>> students = allRows("disStudent");
        List<Map<String, Object>> papers = allRows("disPaper");
        List<Map<String, Object>> teachers = allRows("disTeacher");
        List<Map<String, Object>> classes = allRows("disClass");
        List<Map<String, Object>> departments = allRows("disDepartment");
        Map<String, String> teacherNames = new LinkedHashMap<>();
        for (Map<String, Object> row : teachers) {
            teacherNames.put(textOf(row, "id"), textOf(row, "name"));
        }
        Map<String, String> deptNames = new LinkedHashMap<>();
        for (Map<String, Object> row : departments) {
            deptNames.put(textOf(row, "id"), textOf(row, "name"));
        }
        Map<String, String> classDept = new LinkedHashMap<>();
        for (Map<String, Object> row : classes) {
            classDept.put(textOf(row, "id"), textOf(row, "departmentId"));
        }
        Map<String, Map<String, Object>> paperByStudent = new LinkedHashMap<>();
        for (Map<String, Object> row : papers) {
            String sid = textOf(row, "studentId");
            if (!sid.isEmpty()) {
                paperByStudent.put(sid, row);
            }
        }
        Map<String, long[]> advisorLoad = new LinkedHashMap<>();
        Map<String, long[]> defenseLoad = new LinkedHashMap<>();
        for (Map<String, Object> row : teachers) {
            String tid = textOf(row, "id");
            advisorLoad.put(tid, new long[]{0, capacityOf(row, "advisorCapacity", defaultAdvisor)});
            defenseLoad.put(tid, new long[]{0, capacityOf(row, "defenseCapacity", defaultDefense)});
        }
        for (Map<String, Object> row : papers) {
            long[] a = advisorLoad.get(textOf(row, "teacherId"));
            if (a != null) {
                a[0]++;
            }
            long[] d = defenseLoad.get(textOf(row, "defenseTeacherId"));
            if (d != null) {
                d[0]++;
            }
        }
        List<Map<String, Object>> teacherRows = new ArrayList<>();
        for (Map<String, Object> row : teachers) {
            String tid = textOf(row, "id");
            long[] a = advisorLoad.getOrDefault(tid, new long[]{0, defaultAdvisor});
            long[] d = defenseLoad.getOrDefault(tid, new long[]{0, defaultDefense});
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", tid);
            item.put("name", textOf(row, "name"));
            item.put("teacherNo", textOf(row, "teacherNo"));
            item.put("status", textOf(row, "status"));
            item.put("advisorCapacity", (int) a[1]);
            item.put("advisorUsed", a[0]);
            item.put("advisorRemaining", Math.max(0, a[1] - a[0]));
            item.put("advisorFull", a[0] >= a[1]);
            item.put("defenseCapacity", (int) d[1]);
            item.put("defenseUsed", d[0]);
            item.put("defenseRemaining", Math.max(0, d[1] - d[0]));
            item.put("defenseFull", d[0] >= d[1]);
            teacherRows.add(item);
        }

        // ---- 筛选学生并标注分配缺口与意向满额 ----
        List<Map<String, Object>> studentRows = new ArrayList<>();
        int unassigned = 0;
        int preferredFullCount = 0;
        for (Map<String, Object> row : students) {
            long sc = cohortOfStudent(row);
            if (cohort != null && cohort != sc) {
                continue;
            }
            String dept = classDept.getOrDefault(textOf(row, "classId"), "");
            if (departmentId != null && !departmentId.equals(dept)) {
                continue;
            }
            Map<String, Object> paper = paperByStudent.get(textOf(row, "id"));
            String advisor = paper == null ? "" : textOf(paper, "teacherId");
            String defense = paper == null ? "" : textOf(paper, "defenseTeacherId");
            String preferred = textOf(row, "preferredTeacherId");
            long[] prefLoad = advisorLoad.get(preferred);
            boolean preferredFull = !preferred.isEmpty() && prefLoad != null && prefLoad[0] >= prefLoad[1];
            boolean advisorMissing = advisor.isEmpty();
            boolean defenseMissing = defense.isEmpty();
            if (onlyUnassigned && !advisorMissing && !defenseMissing && !preferredFull) {
                continue;
            }
            if (advisorMissing || defenseMissing) {
                unassigned++;
            }
            if (preferredFull) {
                preferredFullCount++;
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("studentId", textOf(row, "id"));
            item.put("studentNo", textOf(row, "studentNo"));
            item.put("studentName", textOf(row, "name"));
            item.put("status", textOf(row, "status"));
            item.put("cohort", sc);
            item.put("departmentId", dept);
            item.put("departmentName", deptNames.getOrDefault(dept, ""));
            item.put("paperId", paper == null ? "" : textOf(paper, "id"));
            item.put("advisorTeacherId", advisor);
            item.put("advisorTeacherName", teacherNames.getOrDefault(advisor, ""));
            item.put("defenseTeacherId", defense);
            item.put("defenseTeacherName", teacherNames.getOrDefault(defense, ""));
            item.put("preferredTeacherId", preferred);
            item.put("preferredTeacherName", teacherNames.getOrDefault(preferred, ""));
            item.put("preferredFull", preferredFull);
            item.put("advisorMissing", advisorMissing);
            item.put("defenseMissing", defenseMissing);
            item.put("sameTeacher", !advisor.isEmpty() && advisor.equals(defense));
            studentRows.add(item);
        }
        studentRows.sort(Comparator.comparing(r -> textOf(r, "studentNo")));

        // ---- 组装分配概况返回 ----
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("teachers", teacherRows);
        out.put("students", studentRows);
        out.put("defaultAdvisorCapacity", defaultAdvisor);
        out.put("defaultDefenseCapacity", defaultDefense);
        out.put("total", studentRows.size());
        out.put("unassigned", unassigned);
        out.put("preferredFull", preferredFullCount);
        return out;
    }

    /** 管理员手动或自动分配指导老师与答辩老师；两位老师必须不同且受名额限制。 */
    @Transactional
    public Map<String, Object> adminAssignTeachers(PermissionSnapshot admin,
                                                   Map<String, Object> body, String ip) {
        requireAdmin(admin);
        Map<String, Object> input = body == null ? Map.of() : body;
        String mode = asText(input.get("mode")).trim().toUpperCase(java.util.Locale.ROOT);
        if ("AUTO".equals(mode)) {
            return autoAssignTeachers(admin, input, ip);
        }
        String studentId = asText(input.get("studentId")).trim();
        String paperId = asText(input.get("paperId")).trim();
        String advisor = asText(input.get("advisorTeacherId")).trim();
        String defense = asText(input.get("defenseTeacherId")).trim();
        if (advisor.isEmpty() && defense.isEmpty()) {
            throw ApiError.badRequest("请至少指定指导老师或答辩老师");
        }
        DissertationConfig config = getConfig();
        List<Map<String, Object>> papers = allRows("disPaper");
        List<Map<String, Object>> students = allRows("disStudent");
        List<Map<String, Object>> teachers = allRows("disTeacher");
        Map<String, Map<String, Object>> teacherMap = new LinkedHashMap<>();
        for (Map<String, Object> row : teachers) {
            teacherMap.put(textOf(row, "id"), row);
        }
        Map<String, Object> paper = null;
        for (Map<String, Object> row : papers) {
            if ((!paperId.isEmpty() && paperId.equals(textOf(row, "id")))
                    || (!studentId.isEmpty() && studentId.equals(textOf(row, "studentId")))) {
                paper = row;
                break;
            }
        }
        if (paper == null) {
            throw ApiError.notFound("未找到对应的毕业论文");
        }
        String pid = textOf(paper, "id");
        String sid = textOf(paper, "studentId");
        String oldAdvisor = textOf(paper, "teacherId");
        String oldDefense = textOf(paper, "defenseTeacherId");
        String finalAdvisor = advisor.isEmpty() ? oldAdvisor : advisor;
        String finalDefense = defense.isEmpty() ? oldDefense : defense;
        if (!finalAdvisor.isEmpty() && finalAdvisor.equals(finalDefense)) {
            throw ApiError.badRequest("答辩老师不能与指导老师为同一人");
        }
        checkTeacherQuota(finalAdvisor, "指导", "advisorCapacity", "teacherId",
                config.advisorCapacity(), pid, papers, teacherMap);
        checkTeacherQuota(finalDefense, "答辩", "defenseCapacity", "defenseTeacherId",
                config.defenseCapacity(), pid, papers, teacherMap);

        // ---- 事务内写入分配结果并留审计 ----
        Map<String, Object> changes = new LinkedHashMap<>();
        if (!finalAdvisor.isEmpty()) {
            changes.put("teacherId", finalAdvisor);
        }
        if (!finalDefense.isEmpty()) {
            changes.put("defenseTeacherId", finalDefense);
        }
        db.update(meta("disPaper"), pid, changes);
        if (!finalAdvisor.isEmpty()) {
            for (Map<String, Object> student : students) {
                if (sid.equals(textOf(student, "id"))) {
                    db.update(meta("disStudent"), sid, Map.of("teacherId", finalAdvisor));
                    break;
                }
            }
        }
        audit(admin, null, "分配指导与答辩老师", "毕业论文", pid,
                "学生：" + sid + "，指导老师：" + oldAdvisor + " → " + finalAdvisor
                        + "，答辩老师：" + oldDefense + " → " + finalDefense, ip);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("paperId", pid);
        out.put("studentId", sid);
        out.put("advisorTeacherId", finalAdvisor);
        out.put("defenseTeacherId", finalDefense);
        return out;
    }

    /** 自动分配指定届别（可选院系）的指导老师与答辩老师，尊重学生意向与名额上限。 */
    private Map<String, Object> autoAssignTeachers(PermissionSnapshot admin,
                                                   Map<String, Object> body, String ip) {
        if (!body.containsKey("cohort") || body.get("cohort") == null) {
            throw ApiError.badRequest("自动分配需要指定届别");
        }
        long cohort = parseLong(body.get("cohort"), "届别");
        String departmentId = cleanText(asText(body.get("departmentId")), 255);
        boolean overwrite = boolOf(body, "overwrite");
        DissertationConfig config = getConfig();
        List<Map<String, Object>> papers = allRows("disPaper");
        List<Map<String, Object>> students = allRows("disStudent");
        List<Map<String, Object>> teachers = allRows("disTeacher");
        List<Map<String, Object>> classes = allRows("disClass");
        Map<String, String> classDept = new LinkedHashMap<>();
        for (Map<String, Object> row : classes) {
            classDept.put(textOf(row, "id"), textOf(row, "departmentId"));
        }
        Map<String, Map<String, Object>> studentMap = new LinkedHashMap<>();
        for (Map<String, Object> row : students) {
            studentMap.put(textOf(row, "id"), row);
        }
        List<Map<String, Object>> active = new ArrayList<>();
        for (Map<String, Object> row : teachers) {
            if ("ACTIVE".equals(textOf(row, "status"))) {
                active.add(row);
            }
        }
        active.sort(Comparator.comparing(r -> textOf(r, "id")));
        Map<String, long[]> advisorLoad = new LinkedHashMap<>();
        Map<String, long[]> defenseLoad = new LinkedHashMap<>();
        for (Map<String, Object> row : active) {
            String tid = textOf(row, "id");
            advisorLoad.put(tid, new long[]{0, capacityOf(row, "advisorCapacity", config.advisorCapacity())});
            defenseLoad.put(tid, new long[]{0, capacityOf(row, "defenseCapacity", config.defenseCapacity())});
        }
        for (Map<String, Object> row : papers) {
            long[] a = advisorLoad.get(textOf(row, "teacherId"));
            if (a != null) {
                a[0]++;
            }
            long[] d = defenseLoad.get(textOf(row, "defenseTeacherId"));
            if (d != null) {
                d[0]++;
            }
        }

        // ---- 按学生意向与剩余名额选师并收集告警 ----
        List<Map<String, Object>> changes = new ArrayList<>();
        long assignedAdvisor = 0;
        long assignedDefense = 0;
        List<String> warnings = new ArrayList<>();
        for (Map<String, Object> paper : papers) {
            if (cohortOfStudent(studentMap.getOrDefault(textOf(paper, "studentId"), Map.of())) != cohort
                    && intOf(paper, "cohort") != cohort) {
                continue;
            }
            String pid = textOf(paper, "id");
            String sid = textOf(paper, "studentId");
            Map<String, Object> student = studentMap.get(sid);
            if (!departmentId.isEmpty()) {
                String sdept = student == null ? "" : classDept.getOrDefault(textOf(student, "classId"), "");
                if (!departmentId.equals(sdept)) {
                    continue;
                }
            }
            String oldAdvisor = textOf(paper, "teacherId");
            String oldDefense = textOf(paper, "defenseTeacherId");
            String advisor = overwrite ? "" : oldAdvisor;
            String defense = overwrite ? "" : oldDefense;
            String preferred = student == null ? "" : textOf(student, "preferredTeacherId");
            if (advisor.isEmpty()) {
                long[] prefLoad = advisorLoad.get(preferred);
                if (!preferred.isEmpty() && !preferred.equals(defense)
                        && prefLoad != null && prefLoad[0] < prefLoad[1]) {
                    advisor = preferred;
                } else {
                    advisor = pickTeacher(advisorLoad, defense);
                }
                long[] load = advisorLoad.get(advisor);
                if (load != null) {
                    load[0]++;
                }
                assignedAdvisor++;
            }
            if (defense.isEmpty()) {
                defense = pickTeacher(defenseLoad, advisor);
                long[] load = defenseLoad.get(defense);
                if (load != null) {
                    load[0]++;
                }
                assignedDefense++;
            }
            if (advisor.isEmpty() || defense.isEmpty() || advisor.equals(defense)) {
                warnings.add("学生 " + sid + "：可用指导或答辩老师名额不足，请调整名额后重试");
                continue;
            }
            if (!advisor.equals(oldAdvisor) || !defense.equals(oldDefense)) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("paperId", pid);
                item.put("studentId", sid);
                item.put("advisor", advisor);
                item.put("defense", defense);
                changes.add(item);
            }
        }

        // ---- 事务内批量写入并留审计 ----
        if (!changes.isEmpty()) {
            for (Map<String, Object> item : changes) {
                db.update(meta("disPaper"), String.valueOf(item.get("paperId")), Map.of(
                        "teacherId", item.get("advisor"),
                        "defenseTeacherId", item.get("defense")
                ));
                db.update(meta("disStudent"), String.valueOf(item.get("studentId")),
                        Map.of("teacherId", item.get("advisor")));
            }
            audit(admin, null, "自动分配老师", "毕业论文", null,
                    cohort + "届自动分配指导老师 " + assignedAdvisor + " 人、答辩老师 " + assignedDefense + " 人", ip);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("cohort", cohort);
        out.put("covered", changes.size());
        out.put("assigned", changes.size());
        out.put("assignedAdvisor", assignedAdvisor);
        out.put("assignedDefense", assignedDefense);
        out.put("warnings", warnings);
        return out;
    }

    // ---- 内部查询与校验 ----

    /** 从注册表取模型元数据，未注册时返回功能未开放提示。 */
    private ModelMeta meta(String key) {
        ModelMeta meta = crud.registry().get(key);
        if (meta == null) {
            throw ApiError.notFound("毕业论文功能暂未开放");
        }
        return meta;
    }

    /** 校验管理端身份并确认达到管理员等级。 */
    private void requireAdmin(PermissionSnapshot admin) {
        if (admin == null || !admin.isAdminLevel()) {
            throw ApiError.forbidden("没有查看毕业论文管理的权限");
        }
    }

    /** 校验用户侧入口与接口匹配，且账号已关联业务档案。 */
    private void requirePortal(PortalIdentity user, String portal) {
        if (user == null || !portal.equals(user.portal())) {
            throw ApiError.unauthorized("登录状态与当前入口不匹配，请重新登录");
        }
        if (user.profileId() == null || user.profileId().isBlank()) {
            throw ApiError.forbidden("当前账号尚未关联业务档案");
        }
    }

    /** 校验当前账号状态是否可办理业务：学生须在读，教师须在职或休假。 */
    private void checkPortalStatus(PortalIdentity user, String portal) {
        if ("student".equals(portal)) {
            Map<String, Object> student = studentProfile(user.profileId());
            if (!"STUDYING".equals(textOf(student, "status"))) {
                throw ApiError.forbidden("当前学籍状态不允许提交过程材料");
            }
        } else {
            Map<String, Object> teacher = teacherProfile(user.profileId());
            String status = textOf(teacher, "status");
            if (!"ACTIVE".equals(status) && !"ON_LEAVE".equals(status)) {
                throw ApiError.forbidden("当前教师状态不允许办理该业务");
            }
        }
    }

    /** 校验指定阶段是否已过配置截止时间；未配置或格式非法时不拦截。 */
    private void checkDeadline(String stageCode) {
        DissertationConfig config = getConfig();
        String raw = config.deadlines().get(stageCode);
        LocalDateTime deadline = formatDeadlineTime(raw);
        if (deadline != null && LocalDateTime.now().isAfter(deadline)) {
            throw ApiError.badRequest("「" + stageName(stageCode) + "」已超过提交截止时间，无法提交");
        }
    }

    /** 按主键读取业务档案，空编号或不存在时返回档案不存在。 */
    private Map<String, Object> profileById(String key, String id) {
        if (id == null || id.isEmpty()) {
            throw ApiError.notFound("业务档案不存在");
        }
        Map<String, Object> row = byId(key, id);
        if (row == null) {
            throw ApiError.notFound("业务档案不存在");
        }
        return row;
    }

    /** 读取学生档案，供学生端接口注入本人身份。 */
    private Map<String, Object> studentProfile(String id) {
        return profileById("disStudent", id);
    }

    /** 读取教师档案，供教师端状态与统计使用。 */
    private Map<String, Object> teacherProfile(String id) {
        return profileById("disTeacher", id);
    }

    /** 按主键读取毕业论文，不存在时返回论文不存在。 */
    private Map<String, Object> paperById(String id) {
        Map<String, Object> row = byId("disPaper", id);
        if (row == null) {
            throw ApiError.notFound("论文不存在");
        }
        return row;
    }

    /** 按档案编号读取学生本人论文，供学生端强制归属。 */
    private Map<String, Object> ownStudentPaper(String profileId) {
        Query query = Query.of(meta("disPaper")).whereEq("studentId", profileId);
        query.limit = 1L;
        Map<String, Object> row = first("disPaper", query);
        if (row == null) {
            throw ApiError.notFound("尚未找到本人论文");
        }
        return row;
    }

    /** 校验用户是否有权访问该论文：学生仅本人，教师为论文指导老师或学生档案中的指导老师。 */
    private boolean canAccessPaper(PortalIdentity user, String portal, Map<String, Object> paper) {
        if ("student".equals(portal)) {
            return textOf(paper, "studentId").equals(user.profileId());
        }
        if (textOf(paper, "teacherId").equals(user.profileId())) {
            return true;
        }
        Map<String, Object> student = byId("disStudent", textOf(paper, "studentId"));
        return student != null && textOf(student, "teacherId").equals(user.profileId());
    }

    /** 按入口读取用户拥有的论文编号列表，归属条件来自登录态。 */
    private List<String> ownedPaperIds(PortalIdentity user, String portal) {
        Query query = Query.of(meta("disPaper"))
                .whereEq("student".equals(portal) ? "studentId" : "teacherId", user.profileId());
        List<String> ids = new ArrayList<>();
        for (Map<String, Object> row : rows("disPaper", query)) {
            ids.add(textOf(row, "id"));
        }
        return ids;
    }

    /** 按节点序号与版本号升序读取论文过程记录，最多取 MAX_SCAN 条。 */
    private List<Map<String, Object>> progressRows(String paperId) {
        Query query = Query.of(meta("disProgress"))
                .whereEq("paperId", paperId)
                .orderBy("stepNo", false)
                .orderBy("version", false);
        query.limit = (long) MAX_SCAN;
        return rows("disProgress", query);
    }

    /** 读取论文成绩记录，不存在时返回 null。 */
    private Map<String, Object> scoreByPaper(String paperId) {
        Query query = Query.of(meta("disScore")).whereEq("paperId", paperId);
        query.limit = 1L;
        return first("disScore", query);
    }

    /** 按模型读取至多 MAX_SCAN 条记录，用于统计与字典聚合。 */
    private List<Map<String, Object>> allRows(String key) {
        Query query = Query.of(meta(key));
        query.limit = (long) MAX_SCAN;
        return rows(key, query);
    }

    /** 按管理员院系范围、届别、阶段与题名关键字筛选论文，使用元数据查询与参数绑定。 */
    private List<Map<String, Object>> papersInScope(String deptScope, Integer cohort,
                                                    String stage, String keyword) {
        Query query = Query.of(meta("disPaper"));
        if (deptScope != null) {
            if (deptScope.isEmpty()) {
                query.whereEq("id", NO_MATCH);
            } else {
                query.whereEq("departmentId", deptScope);
            }
        }
        if (cohort != null) {
            query.whereEq("cohort", cohort);
        }
        if (stage != null) {
            query.whereEq("currentStage", stage);
        }
        if (keyword != null) {
            query.whereValue("title", OperatorType.LIKE, keyword);
        }
        query.limit = (long) MAX_SCAN;
        return rows("disPaper", query);
    }

    /** 为论文列表补全学生姓名/学号/学籍状态、教师姓名、总评等级、阶段中文名与届别审核锁定状态。 */
    private List<Map<String, Object>> enrichPapers(List<Map<String, Object>> source,
                                                   List<Map<String, Object>> students) {
        if (source.isEmpty()) {
            return List.of();
        }
        Map<String, Map<String, Object>> studentMap = new LinkedHashMap<>();
        for (Map<String, Object> row : students) {
            studentMap.put(textOf(row, "id"), row);
        }
        Map<String, Map<String, Object>> teacherMap = new LinkedHashMap<>();
        for (Map<String, Object> row : allRows("disTeacher")) {
            teacherMap.put(textOf(row, "id"), row);
        }
        Map<String, Map<String, Object>> scoreMap = new LinkedHashMap<>();
        for (Map<String, Object> row : allRows("disScore")) {
            scoreMap.put(textOf(row, "paperId"), row);
        }
        Map<Integer, LockState> lockCache = new TreeMap<>();
        List<Map<String, Object>> out = new ArrayList<>(source.size());
        for (Map<String, Object> paper : source) {
            Map<String, Object> item = new LinkedHashMap<>(paper);
            Map<String, Object> student = studentMap.get(textOf(paper, "studentId"));
            Map<String, Object> teacher = teacherMap.get(textOf(paper, "teacherId"));
            Map<String, Object> score = scoreMap.get(textOf(paper, "id"));
            item.put("studentName", student == null ? "" : textOf(student, "name"));
            item.put("studentNo", student == null ? "" : textOf(student, "studentNo"));
            item.put("studentStatus", student == null ? "" : textOf(student, "status"));
            item.put("teacherName", teacher == null ? "" : textOf(teacher, "name"));
            item.put("comprehensiveScore", score == null ? null : score.get("comprehensiveScore"));
            item.put("grade", score == null ? null : score.get("grade"));
            String stageCode = textOf(item, "currentStage");
            item.put("currentStageName", stageName(stageCode));
            int cohort = (int) intOf(item, "cohort");
            LockState lock = lockCache.computeIfAbsent(cohort, c -> cohortClosed(c, students));
            item.put("reviewLocked", lock.locked());
            item.put("reviewLockReason", lock.reason());
            out.add(item);
        }
        return out;
    }

    /** 查询院系下全部专业编号，最多取 MAX_SCAN 条。 */
    private List<String> professionIdsOf(String deptId) {
        Query query = Query.of(meta("disProfession")).whereEq("departmentId", deptId);
        query.limit = (long) MAX_SCAN;
        List<String> ids = new ArrayList<>();
        for (Map<String, Object> row : rows("disProfession", query)) {
            ids.add(textOf(row, "id"));
        }
        return ids;
    }

    /** 由院系下专业反查班级编号，无专业时返回空列表。 */
    private List<String> classIdsOf(String deptId) {
        List<String> professionIds = professionIdsOf(deptId);
        if (professionIds.isEmpty()) {
            return List.of();
        }
        Query query = Query.of(meta("disClass")).inValues("professionId", professionIds);
        query.limit = (long) MAX_SCAN;
        List<String> ids = new ArrayList<>();
        for (Map<String, Object> row : rows("disClass", query)) {
            ids.add(textOf(row, "id"));
        }
        return ids;
    }

    /** 汇总与院系有关联的指导教师编号：论文所属院系与学生所属班级两条路径。 */
    private List<String> visibleTeacherIds(String deptId) {
        Query query = Query.of(meta("disPaper")).whereEq("departmentId", deptId);
        query.limit = (long) MAX_SCAN;
        Set<String> ids = new TreeSet<>();
        for (Map<String, Object> row : rows("disPaper", query)) {
            String tid = textOf(row, "teacherId");
            if (!tid.isEmpty()) {
                ids.add(tid);
            }
        }
        List<String> classIds = classIdsOf(deptId);
        if (!classIds.isEmpty()) {
            Query sq = Query.of(meta("disStudent")).inValues("classId", classIds);
            sq.limit = (long) MAX_SCAN;
            for (Map<String, Object> row : rows("disStudent", sq)) {
                String tid = textOf(row, "teacherId");
                if (!tid.isEmpty()) {
                    ids.add(tid);
                }
            }
        }
        return new ArrayList<>(ids);
    }

    /** 统计当前可见论文中已提交但超过节点截止日期的在读学生材料数量。 */
    private long overduePapers(List<Map<String, Object>> papers,
                               Map<String, Map<String, Object>> students) {
        DissertationConfig config = getConfig();
        if (config.deadlines().isEmpty() || papers.isEmpty()) {
            return 0;
        }
        Set<String> paperIds = new TreeSet<>();
        for (Map<String, Object> row : papers) {
            paperIds.add(textOf(row, "id"));
        }
        Query query = Query.of(meta("disProgress")).inValues("paperId", paperIds);
        query.limit = (long) MAX_SCAN;
        long count = 0;
        for (Map<String, Object> row : rows("disProgress", query)) {
            String status = textOf(row, "status");
            if (!STATUS_SUBMITTED.equals(status) && !STATUS_PENDING.equals(status)) {
                continue;
            }
            String stageCode = textOf(row, "stageCode");
            LocalDateTime deadline = formatDeadlineTime(config.deadlines().get(stageCode));
            LocalDateTime submitted = formatDeadlineTime(textOf(row, "submittedAt"));
            if (deadline == null || submitted == null || submitted.isAfter(deadline)) {
                continue;
            }
            String paperId = textOf(row, "paperId");
            for (Map<String, Object> paper : papers) {
                if (!paperId.equals(textOf(paper, "id"))) {
                    continue;
                }
                Map<String, Object> student = students.get(textOf(paper, "studentId"));
                if (student != null && "STUDYING".equals(textOf(student, "status"))) {
                    count++;
                }
                break;
            }
        }
        return count;
    }

    /** 按元数据查询并还原为业务字段名列表。 */
    private List<Map<String, Object>> rows(String key, Query query) {
        ModelMeta meta = meta(key);
        return db.selectAll(query).stream().map(raw -> db.toBusinessRow(meta, raw)).toList();
    }

    /** 按元数据查询首行业务字段名。 */
    private Map<String, Object> first(String key, Query query) {
        List<Map<String, Object>> found = rows(key, query);
        return found.isEmpty() ? null : found.getFirst();
    }

    /** 按主键读取业务字段名行，不存在时返回 null。 */
    private Map<String, Object> byId(String key, String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        ModelMeta meta = meta(key);
        Map<String, Object> raw = db.findById(meta, id);
        return raw == null ? null : db.toBusinessRow(meta, raw);
    }

    /** 按字典分页查询并还原业务字段名。 */
    private Map<String, Object> dictionaryPage(String key, Query query, Map<String, String> params) {
        long[] paging = paging(params);
        ModelMeta meta = meta(key);
        PageResult result = db.page(query, paging[0], paging[1]);
        List<Map<String, Object>> rows = result.rows().stream()
                .map(raw -> db.toBusinessRow(meta, raw)).toList();
        Map<String, Object> out = new LinkedHashMap<>(pageJson(result));
        out.put("rows", rows);
        return out;
    }

    /** 写入单条系统设置，存在则更新，不存在则新增，与审计共用当前事务。 */
    private void writeSetting(String key, String value) {
        Query query = Query.of(meta("sysSetting")).whereEq("settingKey", key);
        query.limit = 1L;
        Map<String, Object> existing = first("sysSetting", query);
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("settingValue", value);
        row.put("updatedAt", nowText());
        if (existing != null && !textOf(existing, "id").isEmpty()) {
            db.update(meta("sysSetting"), textOf(existing, "id"), row);
        } else {
            row.put("settingKey", key);
            db.insert(meta("sysSetting"), row);
        }
    }

    /** 在业务事务内同步写入一条操作审计，审计表缺失时降级跳过而不回滚业务。 */
    private void audit(PermissionSnapshot admin, PortalIdentity portal, String action,
                       String model, String targetId, String detail, String ip) {
        ModelMeta auditMeta = crud.registry().get("auditLog");
        if (auditMeta == null) {
            return;
        }
        try {
            Map<String, Object> row = new LinkedHashMap<>();
            if (admin != null) {
                row.put("actorId", admin.uid());
                row.put("actorName", admin.uid());
            } else if (portal != null) {
                row.put("actorId", portal.id());
                row.put("actorName", portal.name());
            }
            row.put("action", action);
            row.put("model", model);
            row.put("targetId", targetId == null ? "" : targetId);
            row.put("detail", detail == null ? "" : detail);
            row.put("ip", ip == null ? "" : ip);
            row.put("createdAt", nowText());
            db.insert(auditMeta, row);
        } catch (RuntimeException e) {
            org.slf4j.LoggerFactory.getLogger(DissertationService.class)
                    .warn("审计写入失败，已降级跳过：{}", Redact.redact(e.getMessage()));
        }
    }

    /** 校验手动分配所选教师状态与名额，满额时返回中文冲突提示。 */
    private void checkTeacherQuota(String teacherId, String kind, String capacityKey,
                                   String paperColumn, int defaultCapacity, String currentPaperId,
                                   List<Map<String, Object>> papers,
                                   Map<String, Map<String, Object>> teacherMap) {
        if (teacherId.isEmpty()) {
            return;
        }
        Map<String, Object> teacher = teacherMap.get(teacherId);
        if (teacher == null) {
            throw ApiError.badRequest(kind + "老师不存在");
        }
        if (!"ACTIVE".equals(textOf(teacher, "status"))) {
            throw ApiError.badRequest("所选" + kind + "老师当前不可分配");
        }
        int cap = capacityOf(teacher, capacityKey, defaultCapacity);
        int used = 0;
        for (Map<String, Object> paper : papers) {
            if (teacherId.equals(textOf(paper, paperColumn)) && !currentPaperId.equals(textOf(paper, "id"))) {
                used++;
            }
        }
        if (used >= cap) {
            throw ApiError.conflict(kind + "老师「" + textOf(teacher, "name") + "」名额已满（"
                    + used + " / " + cap + "），请改选其他老师");
        }
    }

    /** 非管理员一律只看到本院系数据；无归属院系时按无数据处理。 */
    private static String adminScope(PermissionSnapshot admin) {
        return admin.dataScope() == DataScope.ALL ? null
                : (admin.deptId() == null ? "" : admin.deptId());
    }

    /** 读取论文所属届别，优先按学号前缀绑定，档案届别列作为兜底。 */
    private static int paperCohort(Map<String, Object> paper, String studentId) {
        int cohort = (int) intOf(paper, "cohort");
        if (cohort >= 2000 && cohort <= 2100) {
            return cohort;
        }
        if (studentId == null || studentId.isBlank()) {
            studentId = textOf(paper, "studentId");
        }
        int bound = cohortOfStudentNo(studentId);
        return bound > 0 ? bound : cohort;
    }

    /** 把配置窗口映射为对外结构，字段与现网逐项一致。 */
    private static Map<String, Object> configWindows(DissertationConfig config) {
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, DissertationConfig.ScoreWindow> entry : config.windows().entrySet()) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("startAt", entry.getValue().startAt());
            item.put("endAt", entry.getValue().endAt());
            out.put(entry.getKey(), item);
        }
        return out;
    }

    /** 解析日期时间文本，仅用于截止时间比较，格式非法返回 null。 */
    private static LocalDateTime formatDeadlineTime(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return parseDeadline(raw);
    }

    /** 计算百分比并保留两位小数，总数为 0 时返回 0。 */
    private static BigDecimal ratio(long part, long total) {
        if (total == 0) {
            return BigDecimal.ZERO;
        }
        return BigDecimal.valueOf(part).multiply(BigDecimal.valueOf(100))
                .divide(BigDecimal.valueOf(total), 2, java.math.RoundingMode.HALF_UP);
    }

    /** 校验阶段码存在于状态机目录。 */
    private static void requireStage(String code) {
        if (stageIndex(code) < 0) {
            throw ApiError.badRequest("过程节点「" + truncate(code, 32) + "」不存在");
        }
    }

    /** 把配置数值限制在 0 到 upper 之间。 */
    private static BigDecimal boundedDecimal(Object value, String label, BigDecimal upper) {
        BigDecimal parsed = parseDecimal(value, label);
        if (parsed.signum() < 0 || parsed.compareTo(upper) > 0) {
            throw ApiError.badRequest(label + "必须在 0 到 " + upper.stripTrailingZeros().toPlainString() + " 之间");
        }
        return parsed;
    }

    /** 校验默认指导或答辩名额在 1 至 1000 之间。 */
    private static long parseCapacity(Object value, String label) {
        long parsed = parseLong(value, label);
        if (parsed < 1 || parsed > 1000) {
            throw ApiError.badRequest(label + "需在 1 至 1000 之间");
        }
        return parsed;
    }

    /** 解析评分窗口的单个时间，空值按未限制处理。 */
    private static String formatWindowTime(Object value) {
        String text = value == null ? "" : String.valueOf(value).trim();
        if (text.isEmpty()) {
            return "";
        }
        String formatted = formatDeadline(text);
        if (formatted.isEmpty()) {
            throw ApiError.badRequest("评分窗口时间格式不正确，请使用年-月-日 时:分:秒");
        }
        return formatted;
    }

    /** 将任意请求值安全转为字符串，空值返回空串。 */
    private static String asText(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    /** 将对象值转为只读映射，格式不符时抛出中文业务错误。 */
    @SuppressWarnings("unchecked")
    private static Map<String, Object> asMap(Object value, String message) {
        if (!(value instanceof Map<?, ?> map)) {
            throw ApiError.badRequest(message);
        }
        return (Map<String, Object>) map;
    }

    // ---- 材料信息单生成 ----

    /**
     * 依据过程记录生成可打开的材料信息单文档，演示数据只保存材料名，正文由论文与节点信息汇总。
     * 文档仅包含业务字段，不写入技术实现说明。
     */
    private static byte[] renderMaterialPdf(String title, List<String[]> lines) {
        // ---- 正文流：按标题与业务字段拼接中文文本绘制指令 ----
        StringBuilder text = new StringBuilder("BT /F1 13 Tf 56 786 Td 24 TL ");
        appendPdfText(text, title);
        text.append(" T* /F1 10 Tf ");
        for (String[] line : lines) {
            appendPdfText(text, line[0] + "：" + line[1]);
            text.append(" T* ");
        }
        text.append("ET");
        byte[] content = text.toString().getBytes(StandardCharsets.ISO_8859_1);
        // ---- 对象表：目录、页面、中文字体与内容流 ----
        List<byte[]> objects = new ArrayList<>();
        objects.add("%PDF-1.4\n".getBytes(StandardCharsets.ISO_8859_1));
        objects.add("<< /Type /Catalog /Pages 2 0 R >>".getBytes(StandardCharsets.ISO_8859_1));
        objects.add("<< /Type /Pages /Kids [3 0 R] /Count 1 >>".getBytes(StandardCharsets.ISO_8859_1));
        objects.add(("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 595 842] "
                + "/Resources << /Font << /F1 4 0 R >> >> /Contents 5 0 R >>").getBytes(StandardCharsets.ISO_8859_1));
        objects.add(("<< /Type /Font /Subtype /Type0 /BaseFont /STSong-Light "
                + "/Encoding /UniGB-UCS2-H /DescendantFonts [6 0 R] >>").getBytes(StandardCharsets.ISO_8859_1));
        objects.add(("stream\n" + new String(content, StandardCharsets.ISO_8859_1) + "\nendstream").getBytes(StandardCharsets.ISO_8859_1));
        objects.add(("<< /Type /Font /Subtype /CIDFontType0 /BaseFont /STSong-Light "
                + "/CIDSystemInfo << /Registry (Adobe) /Ordering (GB1) /Supplement 2 >> "
                + "/FontDescriptor 7 0 R /DW 1000 >>").getBytes(StandardCharsets.ISO_8859_1));
        objects.add(("<< /Type /FontDescriptor /FontName /STSong-Light /Flags 4 "
                + "/FontBBox [0 -200 1000 900] /ItalicAngle 0 /Ascent 880 /Descent -120 /CapHeight 880 /StemV 80 >>")
                .getBytes(StandardCharsets.ISO_8859_1));

        // ---- 对象输出、偏移记录与交叉引用表组装 ----
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        out.writeBytes(objects.getFirst());
        int[] offsets = new int[objects.size()];
        for (int i = 1; i < objects.size(); i++) {
            offsets[i] = out.size();
            String body = new String(objects.get(i), StandardCharsets.ISO_8859_1);
            if (i == 5) {
                out.writeBytes(("5 0 obj << /Length " + content.length + " >>\n" + body + "\nendobj\n")
                        .getBytes(StandardCharsets.ISO_8859_1));
            } else {
                out.writeBytes((i + " 0 obj " + body + "\nendobj\n").getBytes(StandardCharsets.ISO_8859_1));
            }
        }
        int xref = out.size();
        StringBuilder trailer = new StringBuilder("xref\n0 " + objects.size() + "\n0000000000 65535 f \n");
        for (int i = 1; i < offsets.length; i++) {
            trailer.append(String.format(java.util.Locale.ROOT, "%010d 00000 n \n", offsets[i]));
        }
        trailer.append("trailer << /Size ").append(objects.size()).append(" /Root 1 0 R >>\n")
                .append("startxref\n").append(xref).append("\n%%EOF\n");
        out.writeBytes(trailer.toString().getBytes(StandardCharsets.ISO_8859_1));
        return out.toByteArray();
    }

    /** 以 UTF-16BE 十六进制串写入中文文本，配合中文字体正常显示。 */
    private static void appendPdfText(StringBuilder out, String text) {
        String safe = text == null ? "" : text.replace('\\', ' ').replace('(', ' ').replace(')', ' ');
        out.append('<');
        for (char ch : safe.toCharArray()) {
            out.append(String.format(java.util.Locale.ROOT, "%04X", (int) ch));
        }
        out.append('>');
    }
}
