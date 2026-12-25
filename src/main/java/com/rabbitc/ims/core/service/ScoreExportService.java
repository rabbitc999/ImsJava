package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.db.query.Query;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 教师端学生成绩导出服务：支持 Excel 与 Word 两种成绩表，并提供打印视图数据。
 *
 * <p>成绩行由服务端按论文归属强制过滤，不接收客户端传入的成绩或教师编号；
 * 表头与现网保持一致且只使用业务语言，筛选条件在服务端校验后参数绑定。
 */
@Service
public class ScoreExportService {

    /** 成绩表表头，导出文件与打印视图共用同一组列。 */
    public static final List<String> HEADERS = List.of(
        "学号", "姓名", "届别", "院系", "班级", "论文题目", "论文分", "答辩分", "考试分", "总评", "等级"
    );
    /** 成绩列下标，导出 Excel 时以数值写入便于汇总。 */
    private static final Set<Integer> SCORE_COLUMNS = Set.of(6, 7, 8, 9);
    /** 导出文件名中的日期格式。 */
    private static final DateTimeFormatter STAMP = DateTimeFormatter.ofPattern("yyyyMMdd");
    /** Excel 各列宽度。 */
    private static final List<Integer> WIDTHS = List.of(12, 10, 8, 18, 20, 48, 10, 10, 10, 10, 8);

    /** 公共业务支撑服务。 */
    private final FileAccessService access;

    /**
     * 构造成绩导出服务。
     *
     * @param access 公共业务支撑服务
     */
    public ScoreExportService(FileAccessService access) {
        this.access = access;
    }

    /**
     * 查询当前教师有权查看的成绩行，可按届别、院系与关键词筛选。
     *
     * @param teacher 当前教师身份
     * @param filters 筛选参数，支持 cohort、departmentId、keyword
     * @return 成绩行列表
     */
    public List<ScoreRow> rows(FileAccessService.PortalIdentity teacher, Map<String, String> filters) {
        requireTeacher(teacher);
        List<String> owned = ownedPaperIds(teacher.profileId());
        if (owned.isEmpty()) {
            return List.of();
        }
        Set<String> allowed = new java.util.LinkedHashSet<>(owned);
        // ---- 加载论文、学生、成绩、院系与班级字典 ----
        List<Map<String, Object>> papers = allRows("disPaper");
        List<Map<String, Object>> students = allRows("disStudent");
        List<Map<String, Object>> scores = allRows("disScore");
        List<Map<String, Object>> departments = allRows("disDepartment");
        List<Map<String, Object>> classes = allRows("disClass");
        Map<String, Map<String, Object>> studentMap = new HashMap<>();
        for (Map<String, Object> row : students) {
            studentMap.put(FileAccessService.text(row, "id"), row);
        }
        Map<String, Map<String, Object>> scoreMap = new HashMap<>();
        for (Map<String, Object> row : scores) {
            scoreMap.put(FileAccessService.text(row, "paperId"), row);
        }
        Map<String, String> deptMap = new HashMap<>();
        for (Map<String, Object> row : departments) {
            deptMap.put(FileAccessService.text(row, "id"), FileAccessService.text(row, "name"));
        }
        Map<String, String> classMap = new HashMap<>();
        for (Map<String, Object> row : classes) {
            classMap.put(FileAccessService.text(row, "id"), FileAccessService.text(row, "name"));
        }
        String cohortFilter = clean(filters, "cohort");
        String deptFilter = clean(filters, "departmentId");
        String keyword = clean(filters, "keyword").toLowerCase(Locale.ROOT);
        List<ScoreRow> out = new ArrayList<>();
        for (Map<String, Object> paper : papers) {
            String paperId = FileAccessService.text(paper, "id");
            if (!allowed.contains(paperId)) {
                continue;
            }
            if (!cohortFilter.isEmpty() && !cohortFilter.equals(FileAccessService.text(paper, "cohort"))) {
                continue;
            }
            if (!deptFilter.isEmpty() && !deptFilter.equals(FileAccessService.text(paper, "departmentId"))) {
                continue;
            }
            Map<String, Object> student = studentMap.get(FileAccessService.text(paper, "studentId"));
            Map<String, Object> score = scoreMap.get(paperId);
            String studentNo = student == null ? "" : FileAccessService.text(student, "studentNo");
            String studentName = student == null ? "" : FileAccessService.text(student, "name");
            String title = FileAccessService.text(paper, "title");
            if (!keyword.isEmpty()
                && !studentNo.toLowerCase(Locale.ROOT).contains(keyword)
                && !studentName.toLowerCase(Locale.ROOT).contains(keyword)
                && !title.toLowerCase(Locale.ROOT).contains(keyword)) {
                continue;
            }
            String classId = student == null ? "" : FileAccessService.text(student, "classId");
            out.add(new ScoreRow(
                studentNo,
                studentName,
                FileAccessService.text(paper, "cohort"),
                deptMap.getOrDefault(FileAccessService.text(paper, "departmentId"), ""),
                classMap.getOrDefault(classId, ""),
                title,
                score == null ? "0" : FileAccessService.text(score, "thesisScore"),
                score == null ? "0" : FileAccessService.text(score, "defenseScore"),
                score == null ? "0" : FileAccessService.text(score, "examScore"),
                score == null ? "0" : FileAccessService.text(score, "comprehensiveScore"),
                score == null ? "" : FileAccessService.text(score, "grade")
            ));
        }
        out.sort(Comparator.comparing(ScoreRow::cohort, Comparator.reverseOrder())
            .thenComparing(ScoreRow::studentNo));
        return out;
    }

    /**
     * 按指定格式生成成绩文件，返回字节、MIME 类型与带日期的文件名。
     *
     * @param teacher 当前教师身份
     * @param format 导出格式，支持 xlsx/excel 与 docx/word
     * @param filters 筛选参数
     * @return 导出文件内容与下载信息
     */
    public Download export(FileAccessService.PortalIdentity teacher, String format, Map<String, String> filters) {
        List<ScoreRow> rows = rows(teacher, filters);
        String stamp = LocalDate.now().format(STAMP);
        Map<String, Object> profile = access.requireOne(access.meta("disTeacher"), teacher.profileId());
        String owner = FileAccessService.text(profile, "name");
        String kind = format == null ? "" : format.trim().toLowerCase(Locale.ROOT);
        if ("xlsx".equals(kind) || "excel".equals(kind)) {
            List<List<String>> table = new ArrayList<>();
            for (ScoreRow row : rows) {
                table.add(row.cells());
            }
            return new Download(
                DocxService.renderXlsx("学生成绩表（" + owner + "）", HEADERS, table, SCORE_COLUMNS, WIDTHS),
                "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                "学生成绩表_" + owner + "_" + stamp + ".xlsx"
            );
        }
        if ("docx".equals(kind) || "word".equals(kind)) {
            List<List<String>> table = new ArrayList<>();
            for (ScoreRow row : rows) {
                table.add(row.cells());
            }
            return new Download(
                DocxService.renderTableDocument("学生成绩表（" + owner + "）",
                    "共 " + rows.size() + " 条记录", HEADERS, table),
                "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                "学生成绩表_" + owner + "_" + stamp + ".docx"
            );
        }
        throw ApiError.badRequest("仅支持导出 Excel 或 Word 成绩表");
    }

    /** 将成绩行转换为打印视图所需的字段名映射。 */
    public static Map<String, Object> view(ScoreRow row) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("studentNo", row.studentNo());
        out.put("studentName", row.studentName());
        out.put("cohort", row.cohort());
        out.put("departmentName", row.departmentName());
        out.put("className", row.className());
        out.put("title", row.title());
        out.put("thesisScore", row.thesisScore());
        out.put("defenseScore", row.defenseScore());
        out.put("examScore", row.examScore());
        out.put("comprehensiveScore", row.comprehensiveScore());
        out.put("grade", row.grade());
        return out;
    }

    // ---- 内部读取 ----

    /** 仅允许教师入口访问成绩导出。 */
    private void requireTeacher(FileAccessService.PortalIdentity teacher) {
        if (teacher == null || !"teacher".equals(teacher.portal())) {
            throw ApiError.unauthorized("登录状态与当前入口不匹配，请重新登录");
        }
    }

    /** 按元数据读取内部表全部行，限制在扫描上限内。 */
    private List<Map<String, Object>> allRows(String key) {
        return access.rows(Query.of(access.meta(key)));
    }

    /** 按教师档案编号读取所带学生论文编号。 */
    private List<String> ownedPaperIds(String teacherId) {
        Query query = Query.of(access.meta("disPaper"));
        query.whereEq("teacherId", teacherId);
        List<String> ids = new ArrayList<>();
        for (Map<String, Object> row : access.rows(query)) {
            ids.add(FileAccessService.text(row, "id"));
        }
        return ids;
    }

    /** 读取去空白的筛选参数，缺失时为空串。 */
    private static String clean(Map<String, String> filters, String key) {
        if (filters == null) {
            return "";
        }
        String value = filters.get(key);
        return value == null ? "" : value.trim();
    }

    /** 一行学生成绩，字段均已按数据库真实记录归一。 */
    public record ScoreRow(String studentNo, String studentName, String cohort,
                           String departmentName, String className, String title,
                           String thesisScore, String defenseScore, String examScore,
                           String comprehensiveScore, String grade) {
        /** 按列下标返回用于导出的文本值。 */
        public String cell(int col) {
            return switch (col) {
                case 0 -> studentNo;
                case 1 -> studentName;
                case 2 -> cohort;
                case 3 -> departmentName;
                case 4 -> className;
                case 5 -> title;
                case 6 -> thesisScore;
                case 7 -> defenseScore;
                case 8 -> examScore;
                case 9 -> comprehensiveScore;
                case 10 -> grade;
                default -> "";
            };
        }

        /** 返回与表头顺序一致的全部单元格。 */
        public List<String> cells() {
            List<String> out = new ArrayList<>(HEADERS.size());
            for (int i = 0; i < HEADERS.size(); i++) {
                out.add(cell(i));
            }
            return out;
        }
    }

    /** 导出文件内容、类型与对外文件名。 */
    public record Download(byte[] data, String contentType, String name) {}
}
