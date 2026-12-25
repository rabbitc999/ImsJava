package com.rabbitc.ims.core.service;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 毕业论文配置模型：默认比例、名额、查重阈值、截止日期、评分窗口与按届别比例。
 *
 * <p>配置从系统设置中 {@code dis_} 前缀的键解析；届别结束后比例自动锁定只读，
 * 对外输出字段名与现网完全一致，不返回审计敏感信息。
 */
public record DissertationConfig(
        BigDecimal thesisWeight,
        BigDecimal defenseWeight,
        BigDecimal examWeight,
        int advisorCapacity,
        int defenseCapacity,
        BigDecimal similarityThreshold,
        Map<String, String> deadlines,
        Map<String, ScoreWindow> windows,
        Map<String, CohortWeights> cohortWeights,
        List<Integer> cohorts
) {

    /** 单个过程性评价的评分窗口，起止时间均为 {@code yyyy-MM-dd HH:mm:ss}。 */
    public record ScoreWindow(String startAt, String endAt) {
        /** 空窗口，用于对外表示未配置限制。 */
        public static final ScoreWindow EMPTY = new ScoreWindow("", "");
    }

    /** 单个届别的分数比例，届别结束后锁定不可再修改。 */
    public record CohortWeights(
            int cohort,
            BigDecimal thesisWeight,
            BigDecimal defenseWeight,
            BigDecimal examWeight,
            boolean locked,
            String lockReason
    ) {
        /** 转为对外响应结构，字段与现网逐项一致。 */
        public Map<String, Object> toMap() {
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("cohort", cohort);
            out.put("thesisWeight", thesisWeight.toPlainString());
            out.put("defenseWeight", defenseWeight.toPlainString());
            out.put("examWeight", examWeight.toPlainString());
            out.put("locked", locked);
            out.put("lockReason", lockReason);
            return out;
        }
    }

    /** 构造默认配置，保证设置表无记录时业务仍可运行。 */
    public DissertationConfig() {
        this(
                DissertationSupport.DEFAULT_THESIS_WEIGHT,
                DissertationSupport.DEFAULT_DEFENSE_WEIGHT,
                DissertationSupport.DEFAULT_EXAM_WEIGHT,
                DissertationSupport.DEFAULT_TEACHER_CAPACITY,
                DissertationSupport.DEFAULT_TEACHER_CAPACITY,
                DissertationSupport.DEFAULT_SIMILARITY_THRESHOLD,
                new TreeMap<>(),
                new TreeMap<>(),
                new TreeMap<>(),
                List.of()
        );
    }

    /** 返回指定届别生效的分数比例，未单独配置时使用默认比例。 */
    public CohortWeights weightsFor(int cohort) {
        CohortWeights found = cohortWeights.get(String.valueOf(cohort));
        return found != null ? found : new CohortWeights(
                cohort, thesisWeight, defenseWeight, examWeight, false, ""
        );
    }

    /** 校验指定评价阶段的评分窗口是否开放；未配置窗口或起止时间为空时不限制。 */
    public void checkScoreWindow(String stageCode, String stageName) {
        DissertationSupport.checkScoreWindow(windows, stageCode, stageName);
    }

    /** 转为对外响应结构，字段与现网逐项一致。 */
    public Map<String, Object> toMap() {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("thesisWeight", thesisWeight.toPlainString());
        out.put("defenseWeight", defenseWeight.toPlainString());
        out.put("examWeight", examWeight.toPlainString());
        out.put("advisorCapacity", advisorCapacity);
        out.put("defenseCapacity", defenseCapacity);
        out.put("similarityThreshold", similarityThreshold.toPlainString());
        out.put("deadlines", new LinkedHashMap<>(deadlines));
        Map<String, Object> windowMap = new LinkedHashMap<>();
        for (Map.Entry<String, ScoreWindow> entry : windows.entrySet()) {
            ScoreWindow window = entry.getValue();
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("startAt", window.startAt());
            item.put("endAt", window.endAt());
            windowMap.put(entry.getKey(), item);
        }
        out.put("windows", windowMap);
        Map<String, Object> cohortMap = new LinkedHashMap<>();
        for (Map.Entry<String, CohortWeights> entry : cohortWeights.entrySet()) {
            cohortMap.put(entry.getKey(), entry.getValue().toMap());
        }
        out.put("cohortWeights", cohortMap);
        out.put("cohorts", new ArrayList<>(cohorts));
        return out;
    }

    /** 按设置键值对构造可用配置，并从学生档案归纳届别与锁定状态。 */
    public static DissertationConfig fromSettings(List<Map<String, Object>> settingRows,
                                                  List<Map<String, Object>> studentRows) {
        BigDecimal thesisWeight = DissertationSupport.DEFAULT_THESIS_WEIGHT;
        BigDecimal defenseWeight = DissertationSupport.DEFAULT_DEFENSE_WEIGHT;
        BigDecimal examWeight = DissertationSupport.DEFAULT_EXAM_WEIGHT;
        int advisorCapacity = DissertationSupport.DEFAULT_TEACHER_CAPACITY;
        int defenseCapacity = DissertationSupport.DEFAULT_TEACHER_CAPACITY;
        BigDecimal similarityThreshold = DissertationSupport.DEFAULT_SIMILARITY_THRESHOLD;
        Map<String, String> deadlines = new TreeMap<>();
        Map<String, ScoreWindow> windows = new TreeMap<>();
        Map<String, CohortWeights> cohortWeights = new TreeMap<>();

        // ---- 解析 dis_ 配置键 ----
        for (Map<String, Object> row : settingRows) {
            String key = DissertationSupport.textOf(row, "settingKey");
            String value = DissertationSupport.textOf(row, "settingValue");
            if (value.isEmpty()) {
                continue;
            }
            switch (key) {
                case "dis_thesis_weight" -> thesisWeight = decimalOr(thesisWeight, value);
                case "dis_defense_weight" -> defenseWeight = decimalOr(defenseWeight, value);
                case "dis_exam_weight" -> examWeight = decimalOr(examWeight, value);
                case "dis_advisor_capacity" -> advisorCapacity = intOr(advisorCapacity, value);
                case "dis_defense_capacity" -> defenseCapacity = intOr(defenseCapacity, value);
                case "dis_similarity_threshold" -> similarityThreshold = decimalOr(similarityThreshold, value);
                default -> {
                    if (key.startsWith("dis_deadline_")) {
                        String code = key.substring("dis_deadline_".length());
                        if (DissertationSupport.stageIndex(code) >= 0) {
                            deadlines.put(code, value);
                        }
                    } else if (key.startsWith("dis_window_")) {
                        String code = key.substring("dis_window_".length());
                        if (DissertationSupport.stageIndex(code) >= 0) {
                            String[] parts = value.split("\\|", 2);
                            String start = parts.length > 0 ? parts[0].trim() : "";
                            String end = parts.length > 1 ? parts[1].trim() : "";
                            windows.put(code, new ScoreWindow(start, end));
                        }
                    } else if (key.startsWith("dis_cohort_weights_")) {
                        String rawCohort = key.substring("dis_cohort_weights_".length());
                        try {
                            int cohort = Integer.parseInt(rawCohort.trim());
                            String[] parts = value.split("\\|", -1);
                            if (parts.length >= 3) {
                                BigDecimal tw = decimalOr(null, parts[0]);
                                BigDecimal dw = decimalOr(null, parts[1]);
                                BigDecimal ew = decimalOr(null, parts[2]);
                                if (tw != null && dw != null && ew != null) {
                                    cohortWeights.put(String.valueOf(cohort),
                                            new CohortWeights(cohort, tw, dw, ew, false, ""));
                                }
                            }
                        } catch (NumberFormatException ignored) {
                            // 忽略无法识别的届别配置键
                        }
                    }
                }
            }
        }

        // ---- 从学生档案归纳届别并标注锁定状态 ----
        java.util.TreeSet<Integer> cohorts = new java.util.TreeSet<>();
        for (Map<String, Object> row : studentRows) {
            int cohort = DissertationSupport.cohortOfStudent(row);
            if (cohort >= 2000 && cohort <= 2100) {
                cohorts.add(cohort);
            }
        }
        for (int cohort : cohorts) {
            DissertationSupport.LockState lock = DissertationSupport.cohortLockState(cohort, studentRows);
            String key = String.valueOf(cohort);
            CohortWeights entry = cohortWeights.get(key);
            if (entry == null) {
                entry = new CohortWeights(cohort, thesisWeight, defenseWeight, examWeight, lock.locked(), lock.reason());
            } else {
                entry = new CohortWeights(entry.cohort(), entry.thesisWeight(), entry.defenseWeight(),
                        entry.examWeight(), lock.locked(), lock.reason());
            }
            cohortWeights.put(key, entry);
        }
        return new DissertationConfig(thesisWeight, defenseWeight, examWeight, advisorCapacity,
                defenseCapacity, similarityThreshold, deadlines, windows, cohortWeights, new ArrayList<>(cohorts));
    }

    /** 解析小数，格式非法时返回兜底值。 */
    private static BigDecimal decimalOr(BigDecimal fallback, String raw) {
        try {
            return new BigDecimal(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    /** 解析整数，格式非法时返回兜底值。 */
    private static int intOr(int fallback, String raw) {
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
