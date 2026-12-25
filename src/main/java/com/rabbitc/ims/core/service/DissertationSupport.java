package com.rabbitc.ims.core.service;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.core.model.PageResult;
import com.rabbitc.ims.core.service.DissertationConfig.ScoreWindow;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.Year;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 毕业论文流程的纯业务规则与通用解析工具：阶段目录、届别归档判定、总评换算与参数规范化。
 *
 * <p>本类不访问数据库，所有判定口径与示例系统业务说明保持一致；涉及时间的比较统一以
 * {@link LocalDateTime#now()} 为准，日期解析失败时按业务参数错误或兜底值处理，不向外透出实现细节。
 */
public final class DissertationSupport {

    /** 允许学生提交的节点，须先于阶段目录初始化。 */
    public static final Set<String> STUDENT_STAGES = Set.of(
            "TOPIC_CONFIRM", "PROPOSAL_SUBMIT", "MIDTERM_SUBMIT",
            "DRAFT_SUBMIT", "REVISION_SUBMIT", "FINAL_SUBMIT"
    );

    /** 允许指导教师提交或确认的节点，须先于阶段目录初始化。 */
    public static final Set<String> TEACHER_STAGES = Set.of(
            "TASK_BOOK", "PROPOSAL_REVIEW", "ADVISOR_REVIEW", "SIMILARITY_CHECK",
            "REVIEWER_SCORE", "DEFENSE", "SCORE_ARCHIVE", "ARCHIVE"
    );

    /** 14 个过程节点，序号即状态机顺序。 */
    public static final List<Map<String, Object>> STAGES = stageCatalog();

    /** 过程节点审核通过状态。 */
    public static final String STATUS_APPROVED = "APPROVED";
    /** 过程材料已提交、待审核状态。 */
    public static final String STATUS_SUBMITTED = "SUBMITTED";
    /** 尚未提交或待处理状态。 */
    public static final String STATUS_PENDING = "PENDING";
    /** 审核驳回状态，需修改后重新提交。 */
    public static final String STATUS_REJECTED = "REJECTED";
    /** 因前序节点变更或届别回退而撤销的状态。 */
    public static final String STATUS_ROLLED_BACK = "ROLLED_BACK";

    /** 系统设置中毕业论文配置的键前缀，与站点视觉配置隔离。 */
    public static final String CONFIG_PREFIX = "dis_";
    /** 单页最大条数，防止一次拉取全表。 */
    public static final long MAX_PAGE_SIZE = 100;
    /** 列表最多取数，用于统计计算时的安全上限。 */
    public static final int MAX_SCAN = 5000;
    /** 不匹配的哨兵主键，用于数据范围为空时保证结果为空。 */
    public static final String NO_MATCH = "__no_match__";

    /** 论文成绩默认权重，占比 40%，三项权重之和须为 1。 */
    public static final BigDecimal DEFAULT_THESIS_WEIGHT = new BigDecimal("0.4000");
    /** 答辩成绩默认权重，占比 60%，三项权重之和须为 1。 */
    public static final BigDecimal DEFAULT_DEFENSE_WEIGHT = new BigDecimal("0.6000");
    /** 考试标注成绩默认权重，默认不参与总评，启用时须相应下调论文与答辩权重。 */
    public static final BigDecimal DEFAULT_EXAM_WEIGHT = new BigDecimal("0.0000");
    /** 查重率默认阈值（百分比），超过该阈值视为查重未通过。 */
    public static final BigDecimal DEFAULT_SIMILARITY_THRESHOLD = new BigDecimal("30.0000");
    /** 教师默认指导与答辩名额，用于未单独配置名额时的上限兜底。 */
    public static final int DEFAULT_TEACHER_CAPACITY = 10;

    /** 常见日期时间格式，按从精确到粗略的顺序尝试。 */
    private static final List<DateTimeFormatter> DATE_TIME_FORMATS = List.of(
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm"),
            DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm:ss"),
            DateTimeFormatter.ofPattern("yyyy/MM/dd HH:mm")
    );
    /** 对外统一输出的时间格式。 */
    private static final DateTimeFormatter OUTPUT_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss");
    /** 日期格式，仅给日期时按当天 23:59:59 处理。 */
    private static final DateTimeFormatter DATE_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd");

    /** 届别归档与审核锁定状态。 */
    public record LockState(boolean locked, String reason) {}

    /** 工具类的阶段目录项。 */
    public record Stage(String code, String name) {}

    /** 工具类不允许实例化。 */
    private DissertationSupport() {}

    // ---- 阶段目录与成绩换算 ----

    /** 生成 14 个过程节点的步骤条目录，标注学生与教师各自可提交的节点。 */
    private static List<Map<String, Object>> stageCatalog() {
        List<Map<String, Object>> out = new ArrayList<>();
        List<Stage> stages = stages();
        for (int i = 0; i < stages.size(); i++) {
            Stage stage = stages.get(i);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("stepNo", i + 1);
            item.put("stageCode", stage.code());
            item.put("stageName", stage.name());
            item.put("studentSubmit", STUDENT_STAGES.contains(stage.code()));
            item.put("teacherSubmit", TEACHER_STAGES.contains(stage.code()));
            out.add(item);
        }
        return List.copyOf(out);
    }

    /** 返回 14 个过程节点的顺序列表。 */
    public static List<Stage> stages() {
        return List.of(
                new Stage("TOPIC_CONFIRM", "选题确认"),
                new Stage("TASK_BOOK", "任务书下达"),
                new Stage("PROPOSAL_SUBMIT", "提交开题报告"),
                new Stage("PROPOSAL_REVIEW", "开题评审通过"),
                new Stage("MIDTERM_SUBMIT", "提交中期检查"),
                new Stage("DRAFT_SUBMIT", "提交初稿"),
                new Stage("ADVISOR_REVIEW", "指导教师审阅通过"),
                new Stage("REVISION_SUBMIT", "提交修改稿"),
                new Stage("SIMILARITY_CHECK", "查重检测通过"),
                new Stage("REVIEWER_SCORE", "评阅教师评阅完成"),
                new Stage("FINAL_SUBMIT", "提交定稿"),
                new Stage("DEFENSE", "答辩完成"),
                new Stage("SCORE_ARCHIVE", "成绩归档"),
                new Stage("ARCHIVE", "材料归档完成")
        );
    }

    /** 取得过程节点的中文名称，未知阶段码回退为「过程评价」。 */
    public static String stageLabel(String code) {
        return stageName(code, "过程评价");
    }

    /** 取得过程节点的中文名称，未知阶段码返回空串。 */
    public static String stageName(String code) {
        return stageName(code, "");
    }

    /** 按阶段码查中文名称，未知时返回兜底文案。 */
    private static String stageName(String code, String fallback) {
        if (code == null) {
            return fallback;
        }
        for (Stage stage : stages()) {
            if (stage.code().equals(code)) {
                return stage.name();
            }
        }
        return fallback;
    }

    /** 返回阶段码在状态机中的下标（从 0 开始），未知返回 -1。 */
    public static int stageIndex(String code) {
        if (code == null) {
            return -1;
        }
        List<Stage> stages = stages();
        for (int i = 0; i < stages.size(); i++) {
            if (stages.get(i).code().equals(code)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 按论文、答辩、考试三项比例计算总评成绩，保留一位小数（四舍五入）。
     * 学生没有考试标注成绩时，考试权重按论文与答辩权重等比回摊，避免无考试学生被扣分。
     */
    public static BigDecimal comprehensiveScore(BigDecimal thesis, BigDecimal defense,
                                                 BigDecimal exam, BigDecimal thesisWeight,
                                                 BigDecimal defenseWeight, BigDecimal examWeight) {
        BigDecimal tw = nvl(thesisWeight);
        BigDecimal dw = nvl(defenseWeight);
        BigDecimal ew = nvl(examWeight);
        if (exam == null || ew.compareTo(BigDecimal.ZERO) <= 0) {
            BigDecimal base = tw.add(dw);
            if (base.compareTo(BigDecimal.ZERO) > 0) {
                tw = tw.divide(base, 8, RoundingMode.HALF_UP);
                dw = dw.divide(base, 8, RoundingMode.HALF_UP);
            } else {
                tw = BigDecimal.ZERO;
                dw = BigDecimal.ONE;
            }
            ew = BigDecimal.ZERO;
        }
        return nvl(thesis).multiply(tw)
                .add(nvl(defense).multiply(dw))
                .add((exam == null ? BigDecimal.ZERO : exam).multiply(ew))
                .setScale(1, RoundingMode.HALF_UP);
    }

    /** 按总评成绩换算等级：90 优秀、80 良好、70 中等、60 及格，低于 60 不及格。 */
    public static String gradeOf(BigDecimal score) {
        BigDecimal value = nvl(score);
        if (value.compareTo(new BigDecimal("90")) >= 0) {
            return "优秀";
        }
        if (value.compareTo(new BigDecimal("80")) >= 0) {
            return "良好";
        }
        if (value.compareTo(new BigDecimal("70")) >= 0) {
            return "中等";
        }
        if (value.compareTo(new BigDecimal("60")) >= 0) {
            return "及格";
        }
        return "不及格";
    }

    /** 校验三项分数比例是否合法：均在 0 到 1 之间且总和为 1。 */
    public static void validateWeights(BigDecimal thesis, BigDecimal defense, BigDecimal exam) {
        if (isOutOfUnit(thesis) || isOutOfUnit(defense) || isOutOfUnit(exam)) {
            throw ApiError.badRequest("论文、答辩与考试比例均需在 0 到 1 之间");
        }
        BigDecimal sum = nvl(thesis).add(nvl(defense)).add(nvl(exam));
        if (sum.subtract(BigDecimal.ONE).abs().compareTo(new BigDecimal("0.0001")) > 0) {
            throw ApiError.badRequest("论文成绩、答辩成绩与考试标注成绩的权重之和必须为 1");
        }
    }

    /** 判断数值是否超出 0~1 区间。 */
    private static boolean isOutOfUnit(BigDecimal value) {
        return value == null || value.signum() < 0 || value.compareTo(BigDecimal.ONE) > 0;
    }

    /** 校验成绩必须在 0 到 100 之间。 */
    public static void checkScoreRange(BigDecimal score, String label) {
        if (score == null || score.signum() < 0 || score.compareTo(new BigDecimal("100")) > 0) {
            throw ApiError.badRequest(label + "必须在 0 到 100 之间");
        }
    }

    // ---- 届别绑定与归档锁定 ----

    /**
     * 按学号前缀绑定届别：21 对应 2025 届、22 对应 2026 届、23 对应 2027 届。
     * 其他前缀返回 0，调用方回退到档案中的届别字段。
     */
    public static int cohortOfStudentNo(String studentNo) {
        if (studentNo == null || studentNo.length() < 2) {
            return 0;
        }
        return switch (studentNo.trim().substring(0, 2)) {
            case "21" -> 2025;
            case "22" -> 2026;
            case "23" -> 2027;
            default -> 0;
        };
    }

    /** 从学生档案读取届别，优先按学号前缀绑定，无法识别时回退到届别列。 */
    public static int cohortOfStudent(Map<String, Object> row) {
        int fromNo = cohortOfStudentNo(textOf(row, "studentNo"));
        return fromNo > 0 ? fromNo : (int) intOf(row, "cohort");
    }

    /**
     * 判断届别是否已结束归档：当前年份大于届别年份，或该届学生已全部毕业且无在读/休学时视为已归档。
     * 已结束的届别不再允许审核过程材料或提交过程材料。
     */
    public static LockState cohortClosed(int cohort, List<Map<String, Object>> studentRows) {
        int currentYear = Year.now().getValue();
        if (currentYear > cohort) {
            return new LockState(true, cohort + "届已过");
        }
        int total = 0;
        int graduated = 0;
        int active = 0;
        for (Map<String, Object> row : studentRows) {
            if (cohortOfStudent(row) != cohort) {
                continue;
            }
            total++;
            String status = textOf(row, "status");
            if ("STUDYING".equals(status) || "SUSPENDED".equals(status)) {
                active++;
            } else if ("GRADUATED".equals(status)) {
                graduated++;
            }
        }
        if (total > 0 && graduated > 0 && active == 0) {
            return new LockState(true, cohort + "届已全部毕业归档");
        }
        return new LockState(false, "");
    }

    /** 判断届别是否已结束并锁定分数比例，返回带中文原因的锁定状态。 */
    public static LockState cohortLockState(int cohort, List<Map<String, Object>> studentRows) {
        LockState state = cohortClosed(cohort, studentRows);
        return state.locked() ? new LockState(true, state.reason() + "，分数比例不可修改") : state;
    }

    // ---- 参数与行解析 ----

    /** 校验指定评价阶段的评分窗口是否开放；未配置窗口或起止时间为空时不限制。 */
    public static void checkScoreWindow(Map<String, ScoreWindow> windows, String stageCode, String stageName) {
        ScoreWindow window = windows == null ? null : windows.get(stageCode);
        if (window == null) {
            return;
        }
        String start = window.startAt() == null ? "" : window.startAt().trim();
        String end = window.endAt() == null ? "" : window.endAt().trim();
        if (start.isEmpty() && end.isEmpty()) {
            return;
        }
        LocalDateTime current = LocalDateTime.now();
        if (!start.isEmpty()) {
            LocalDateTime startAt = parseDeadline(start);
            if (startAt == null) {
                throw ApiError.badRequest("评分窗口开始时间格式不正确");
            }
            if (current.isBefore(startAt)) {
                throw ApiError.badRequest(stageName + "评分窗口尚未开放");
            }
        }
        if (!end.isEmpty()) {
            LocalDateTime endAt = parseDeadline(end);
            if (endAt == null) {
                throw ApiError.badRequest("评分窗口结束时间格式不正确");
            }
            if (current.isAfter(endAt)) {
                throw ApiError.badRequest(stageName + "评分窗口已关闭");
            }
        }
    }

    /** 解析常见日期时间格式；仅给日期时按当天 23:59:59 处理，无法解析返回 null。 */
    public static LocalDateTime parseDeadline(String text) {
        if (text == null || text.isBlank()) {
            return null;
        }
        String raw = text.trim();
        for (DateTimeFormatter formatter : DATE_TIME_FORMATS) {
            try {
                return LocalDateTime.parse(raw, formatter);
            } catch (DateTimeParseException ignored) {
                // 尝试下一种常见格式
            }
        }
        try {
            return LocalDate.parse(raw, DATE_FORMAT).atTime(23, 59, 59);
        } catch (DateTimeParseException ignored) {
            return null;
        }
    }

    /** 按统一格式输出当前时间。 */
    public static String nowText() {
        return LocalDateTime.now().format(OUTPUT_FORMAT);
    }

    /** 格式化已经解析的日期时间，无法解析时返回空串。 */
    public static String formatDeadline(String text) {
        LocalDateTime parsed = parseDeadline(text);
        return parsed == null ? "" : parsed.format(OUTPUT_FORMAT);
    }

    /** 读取行中的字符串字段，非字符串或缺字段返回空串。 */
    public static String textOf(Map<String, ?> row, String key) {
        if (row == null) {
            return "";
        }
        Object value = row.get(key);
        return value == null ? "" : String.valueOf(value).trim();
    }

    /** 读取整数或数字字符串行字段，无法解析时返回 0。 */
    public static long intOf(Map<String, ?> row, String key) {
        Object value = row == null ? null : row.get(key);
        if (value instanceof Number n) {
            return n.longValue();
        }
        if (value != null) {
            try {
                return Long.parseLong(String.valueOf(value).trim());
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    /** 将字符串或数字转换为 Decimal，无法转换时返回 null。 */
    public static BigDecimal decimalOf(Map<String, ?> row, String key) {
        Object value = row == null ? null : row.get(key);
        if (value == null) {
            return null;
        }
        try {
            return new BigDecimal(String.valueOf(value).trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /** 强制把成绩或权重解析为 Decimal，缺失或格式错误时返回带字段名的参数错误。 */
    public static BigDecimal parseDecimal(Object value, String label) {
        if (value == null) {
            throw ApiError.badRequest(label + "必须是数字");
        }
        try {
            return new BigDecimal(String.valueOf(value).trim());
        } catch (NumberFormatException ignored) {
            throw ApiError.badRequest(label + "格式不正确");
        }
    }

    /** 解析整数输入，缺失或格式错误时返回带字段名的参数错误。 */
    public static long parseLong(Object value, String label) {
        if (value == null) {
            throw ApiError.badRequest(label + "必须是整数");
        }
        try {
            return Long.parseLong(String.valueOf(value).trim());
        } catch (NumberFormatException ignored) {
            throw ApiError.badRequest(label + "必须是整数");
        }
    }

    /** 解析可选评分项：空值或 JSON null 视为未填，否则校验 0~100 范围。 */
    public static BigDecimal optionalScore(Object value, String label) {
        if (value == null || (value instanceof String s && s.isBlank())) {
            return null;
        }
        BigDecimal decimal = parseDecimal(value, label);
        checkScoreRange(decimal, label);
        return decimal;
    }

    /** 兼容布尔、字符串（1/true/yes）与数字三种布尔表达，缺失时返回 false。 */
    public static boolean boolOf(Map<String, ?> map, String key) {
        Object value = map == null ? null : map.get(key);
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.longValue() != 0;
        }
        if (value instanceof String s) {
            return Set.of("1", "true", "yes").contains(s.trim().toLowerCase(Locale.ROOT));
        }
        return false;
    }

    /** 读取教师名额字段，为空或非法时回退默认名额。 */
    public static int capacityOf(Map<String, ?> row, String key, int defaultCapacity) {
        Object value = row == null ? null : row.get(key);
        if (value instanceof Number n) {
            return n.intValue();
        }
        if (value instanceof String s) {
            try {
                return Integer.parseInt(s.trim());
            } catch (NumberFormatException ignored) {
                return defaultCapacity;
            }
        }
        return defaultCapacity;
    }

    /** 从负载表中选出剩余名额最多且不是 exclude 的老师；全员满额或无候选时返回空串。 */
    public static String pickTeacher(Map<String, long[]> load, String exclude) {
        String best = "";
        long bestRemaining = 0;
        for (Map.Entry<String, long[]> entry : load.entrySet()) {
            String tid = entry.getKey();
            long used = entry.getValue()[0];
            long cap = entry.getValue()[1];
            if (tid.equals(exclude) || used >= cap) {
                continue;
            }
            long remaining = cap - used;
            if (remaining > bestRemaining) {
                bestRemaining = remaining;
                best = tid;
            }
        }
        return best;
    }

    /** 解析分页参数并限制单页上限。 */
    public static long[] paging(Map<String, String> params) {
        long page = clamp(paramLong(params, "page"), 1, 100_000, 1);
        long size = clamp(paramLong(params, "size"), 1, MAX_PAGE_SIZE, 20);
        return new long[]{page, size};
    }

    /** 读取并截断查询文本参数，空白按未传处理。 */
    public static String paramText(Map<String, String> params, String key) {
        if (params == null) {
            return null;
        }
        String raw = params.get(key);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        return truncate(raw.trim(), 64);
    }

    /** 解析整数查询参数，非法或缺失时返回 null。 */
    public static Integer paramInt(Map<String, String> params, String key) {
        if (params == null) {
            return null;
        }
        String raw = params.get(key);
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return Integer.valueOf(raw.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    /** 排序字段白名单校验，不在允许列表时回退默认值。 */
    public static String whitelist(String value, Set<String> allowed, String fallback) {
        return value != null && allowed.contains(value) ? value : fallback;
    }

    /** 去除首尾空白并按字符数截断文本，用于说明、评语与附件名。 */
    public static String cleanText(String raw, int maxChars) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        return trimmed.length() <= maxChars ? trimmed : trimmed.substring(0, maxChars);
    }

    /** 按字符数截断文本，超长时以省略号结尾。 */
    public static String truncate(String raw, int maxChars) {
        if (raw == null) {
            return "";
        }
        String trimmed = raw.trim();
        return trimmed.length() <= maxChars ? trimmed : trimmed.substring(0, maxChars - 1) + "…";
    }

    /** 为同一过程节点生成递增版本号，格式为「主版本号.0」。 */
    public static String nextVersion(List<Map<String, Object>> rows, long stepNo) {
        long max = 0;
        for (Map<String, Object> row : rows) {
            if (intOf(row, "stepNo") != stepNo) {
                continue;
            }
            String version = textOf(row, "version");
            int dot = version.indexOf('.');
            String major = dot < 0 ? version : version.substring(0, dot);
            try {
                max = Math.max(max, Long.parseLong(major));
            } catch (NumberFormatException ignored) {
                // 忽略历史版本号的异常格式
            }
        }
        return (max + 1) + ".0";
    }

    /** 把分页结果转成对外一致的 JSON 响应体。 */
    public static Map<String, Object> pageJson(PageResult result) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rows", result.rows());
        out.put("total", result.total());
        out.put("page", result.page());
        out.put("size", result.size());
        out.put("pages", result.pages());
        return out;
    }

    /** 生成空页响应，用于数据范围无可见记录时快速返回。 */
    public static Map<String, Object> pageEmpty(Map<String, String> params) {
        long[] paging = paging(params);
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rows", List.of());
        out.put("total", 0L);
        out.put("page", paging[0]);
        out.put("size", paging[1]);
        out.put("pages", 0L);
        return out;
    }

    /** 读取查询参数中的整数，非法时返回默认值。 */
    private static long paramLong(Map<String, String> params, String key) {
        if (params == null) {
            return 0;
        }
        String raw = params.get(key);
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    /** 把数值限制在指定区间内。 */
    private static long clamp(long value, long min, long max, long fallback) {
        if (value <= 0) {
            return fallback;
        }
        return Math.min(max, Math.max(min, value));
    }

    /** 空值按零处理，避免成绩计算出现空指针。 */
    private static BigDecimal nvl(BigDecimal value) {
        return value == null ? BigDecimal.ZERO : value;
    }
}
