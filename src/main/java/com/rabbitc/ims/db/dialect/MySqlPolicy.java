package com.rabbitc.ims.db.dialect;

import com.rabbitc.ims.common.ApiError;
import com.rabbitc.ims.common.meta.FieldDef;
import com.rabbitc.ims.common.meta.RustType;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * MySQL 专属兼容策略：结构能力白名单、索引键长预算与事务模式。
 *
 * <p>物理约束集中在四类：禁止外键与级联删除、禁止枚举列与触发器、索引键长不得超过
 * 实例上限、避免长事务持有元数据锁。联合索引本身允许，但按 InnoDB 键长预算判定：
 * 文本列按 utf8mb4 每字符 4 字节估算，二级索引额外叠加隐式追加的主键字节。
 * 事务默认严格短事务，超过告警阈值时记录内部日志以排查锁与元数据锁风险。
 */
public final class MySqlPolicy {

    /** MySQL 8.0 / 5.7.7+ 在 DYNAMIC 行格式、16KB 页下的单索引键长上限（字节）。 */
    public static final int MYSQL_MAX_INDEX_KEY_BYTES = 3072;
    /** 兼容旧版 COMPACT 行格式或 8KB 页时的保守上限（字节）。 */
    public static final int MYSQL_LEGACY_INDEX_KEY_BYTES = 767;
    /** 严格短事务超过该毫秒数时记录内部告警。 */
    public static final long SLOW_TX_WARN_MS = 500L;

    /** 内部日志器，仅输出非敏感结构摘要。 */
    private static final Logger LOG = LoggerFactory.getLogger(MySqlPolicy.class);

    /** 当前进程使用的 MySQL 索引键长上限（字节）。 */
    private static final AtomicInteger INDEX_KEY_LIMIT = new AtomicInteger(MYSQL_MAX_INDEX_KEY_BYTES);

    /** 当前进程使用的 MySQL 事务模式。 */
    private static volatile TxMode txMode = TxMode.STRICT;

    /** 工具类不允许实例化。 */
    private MySqlPolicy() {}

    /** MySQL 事务模式：控制普通写入是否包在显式短事务内。 */
    public enum TxMode {
        /** 严格短事务（默认），按官方建议减少频繁提交带来的刷盘开销。 */
        STRICT,
        /** 自动提交优先，仅在锁竞争特别敏感时显式启用。 */
        AUTOCOMMIT_FIRST;

        /**
         * 解析配置中的事务模式，无法识别时回退到严格短事务。
         *
         * @param value 配置字符串
         * @return 事务模式
         */
        public static TxMode fromName(String value) {
            return value != null && "autocommit_first".equalsIgnoreCase(value.trim())
                    ? AUTOCOMMIT_FIRST : STRICT;
        }

        /** 返回配置使用的稳定名称。 */
        public String configName() {
            return this == AUTOCOMMIT_FIRST ? "autocommit_first" : "strict";
        }
    }

    /** 返回当前生效的 MySQL 索引键长上限（字节）。 */
    public static int indexKeyLimit() {
        return INDEX_KEY_LIMIT.get();
    }

    /** 设置当前进程的索引键长上限，超出合理区间时回退到 3072 字节。 */
    public static void setIndexKeyLimit(int bytes) {
        INDEX_KEY_LIMIT.set(bytes >= 256 && bytes <= MYSQL_MAX_INDEX_KEY_BYTES
                ? bytes : MYSQL_MAX_INDEX_KEY_BYTES);
    }

    /** 返回当前生效的 MySQL 事务模式。 */
    public static TxMode txMode() {
        return txMode;
    }

    /** 设置当前进程的 MySQL 事务模式；空值回退到严格短事务。 */
    public static void setTxMode(String value) {
        txMode = TxMode.fromName(value);
    }

    /**
     * 估算字段作为 MySQL 索引列时占用的字节数（按 utf8mb4 最坏情况）。
     *
     * @param rust 字段承载类型
     * @return 索引列字节数，大对象返回 0
     */
    public static int columnKeyBytes(RustType rust) {
        return switch (rust) {
            case STR, ENUM -> 255 * 4;
            case INT -> 4;
            case LONG -> 8;
            case DECIMAL -> 10;
            case BOOL -> 1;
            case DATE -> 3;
            case DATE_TIME -> 8;
            case BYTES -> 0;
        };
    }

    /**
     * 计算 InnoDB 二级索引键长：索引列字节之和加隐式追加的主键字节。
     *
     * @param columns 索引列字节数清单
     * @param pkBytes 主键字节数，计算主键自身索引时传 0
     * @return 保守索引键长上界
     */
    public static int indexBytes(int[] columns, int pkBytes) {
        int sum = 0;
        for (int bytes : columns) {
            sum += bytes;
        }
        return sum + pkBytes;
    }

    /**
     * 校验单个字段索引的键长预算，超限时返回不泄露实现细节的业务错误。
     *
     * @param field 索引字段元数据
     * @param pkField 主键字段元数据
     */
    public static void checkFieldIndex(FieldDef field, FieldDef pkField) {
        int bytes = indexBytes(new int[]{columnKeyBytes(field.rust)}, columnKeyBytes(pkField.rust));
        checkIndexBudget(bytes);
    }

    /**
     * 校验索引键长是否在当前实例预算内。
     *
     * @param keyBytes 索引键长字节数
     */
    public static void checkIndexBudget(int keyBytes) {
        int limit = indexKeyLimit();
        if (keyBytes > limit) {
            LOG.error("结构约束拦截：索引键长 {} 字节超出实例上限 {} 字节", keyBytes, limit);
            throw ApiError.internal("当前数据库结构不受支持，请联系管理员");
        }
    }

    /**
     * 校验 MySQL 语句是否满足结构白名单与索引键长预算。
     *
     * @param sql 已生成的 MySQL 语句
     * @param indexKeyBytes 调用方基于元数据精确核算的索引字节数，可为 {@code null}
     */
    public static void checkSql(String sql, Integer indexKeyBytes) {
        if (sql == null || sql.isBlank()) {
            return;
        }
        String normalized = compact(unquotedUpper(sql));
        // ---- 禁用结构关键字 ----
        String[][] forbidden = {
            {"FOREIGN KEY", "外键约束"},
            {"ON DELETE CASCADE", "级联删除"},
            {"ON UPDATE CASCADE", "级联更新"},
            {"CREATE TRIGGER", "触发器"},
            {"ENUM(", "枚举类型"}
        };
        for (String[] item : forbidden) {
            if (normalized.contains(item[0])) {
                LOG.error("结构约束白名单拦截了不支持的语句：{}", item[1]);
                throw ApiError.internal("当前数据库结构不受支持，请联系管理员");
            }
        }
        // ---- 索引键长预算 ----
        if (indexKeyBytes != null) {
            checkIndexBudget(indexKeyBytes);
        }
        checkCreateTableIndexBudget(sql);
    }

    /** 去掉反引号标识符与单引号字面量，并把剩余关键字转为大写。 */
    private static String unquotedUpper(String sql) {
        StringBuilder out = new StringBuilder(sql.length());
        int i = 0;
        while (i < sql.length()) {
            char ch = sql.charAt(i);
            if (ch == '`') {
                i++;
                while (i < sql.length()) {
                    if (sql.charAt(i) == '`') {
                        if (i + 1 < sql.length() && sql.charAt(i + 1) == '`') {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                out.append(' ');
            } else if (ch == '\'') {
                i++;
                while (i < sql.length()) {
                    char inner = sql.charAt(i);
                    if (inner == '\\') {
                        i += 2;
                        continue;
                    }
                    if (inner == '\'') {
                        if (i + 1 < sql.length() && sql.charAt(i + 1) == '\'') {
                            i += 2;
                            continue;
                        }
                        i++;
                        break;
                    }
                    i++;
                }
                out.append(' ');
            } else {
                out.append(Character.toUpperCase(ch));
                i++;
            }
        }
        return out.toString();
    }

    /** 压缩连续空白并去掉括号内侧空格，便于关键字稳定匹配。 */
    private static String compact(String text) {
        String[] tokens = text.trim().split("\\s+");
        String joined = String.join(" ", tokens);
        StringBuilder out = new StringBuilder(joined.length());
        for (int i = 0; i < joined.length(); i++) {
            char ch = joined.charAt(i);
            if (ch == ' ' && (out.length() == 0 || out.charAt(out.length() - 1) == '('
                    || out.charAt(out.length() - 1) == ',')) {
                continue;
            }
            out.append(ch);
        }
        return out.toString().replace(" )", ")");
    }

    /** 按顶层逗号切分建表定义，括号内与反引号内的逗号不切分。 */
    private static List<String> splitTopLevel(String text) {
        List<String> parts = new ArrayList<>();
        int depth = 0;
        boolean inIdent = false;
        int start = 0;
        for (int i = 0; i < text.length(); i++) {
            char ch = text.charAt(i);
            if (ch == '`') {
                inIdent = !inIdent;
            } else if (ch == '(' && !inIdent) {
                depth++;
            } else if (ch == ')' && !inIdent) {
                depth = Math.max(0, depth - 1);
            } else if (ch == ',' && !inIdent && depth == 0) {
                parts.add(text.substring(start, i));
                start = i + 1;
            }
        }
        parts.add(text.substring(start));
        return parts;
    }

    /** 去掉反引号包裹并还原翻倍转义。 */
    private static String unquoteIdent(String token) {
        String trimmed = token.trim();
        if (trimmed.startsWith("`") && trimmed.endsWith("`") && trimmed.length() >= 2) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        return trimmed.replace("``", "`").toLowerCase(Locale.ROOT);
    }

    /** 从列定义片段估算列类型占用的字节数。 */
    private static int estimateDefinitionBytes(String definition) {
        String upper = definition.toUpperCase(Locale.ROOT);
        for (String prefix : new String[]{"VARCHAR(", "CHAR("}) {
            int pos = upper.indexOf(prefix);
            if (pos >= 0) {
                int end = pos + prefix.length();
                while (end < upper.length() && Character.isDigit(upper.charAt(end))) {
                    end++;
                }
                if (end > pos + prefix.length()) {
                    return Integer.parseInt(upper.substring(pos + prefix.length(), end)) * 4;
                }
            }
        }
        if (upper.contains("LONGBLOB") || upper.contains("LONGTEXT")
                || upper.contains("TEXT") || upper.contains("BLOB")) {
            return 0;
        }
        if (upper.contains("BIGINT")) return 8;
        if (upper.contains("DECIMAL")) return 10;
        if (upper.contains("TINYINT")) return 1;
        if (upper.contains("INT")) return 4;
        if (upper.contains("DATETIME")) return 8;
        if (upper.contains("DATE")) return 3;
        return 0;
    }

    /** 提取括号内的索引列名清单。 */
    private static List<String> parenColumns(String text) {
        int open = text.indexOf('(');
        if (open < 0) return List.of();
        int close = text.indexOf(')', open + 1);
        if (close < 0) return List.of();
        List<String> out = new ArrayList<>();
        for (String part : splitTopLevel(text.substring(open + 1, close))) {
            String first = part.trim().split("\\s+")[0];
            String name = unquoteIdent(first);
            if (!name.isEmpty()) {
                out.add(name);
            }
        }
        return out;
    }

    /** 核算建表语句中主键与各索引的键长预算。 */
    private static void checkCreateTableIndexBudget(String sql) {
        String upper = unquotedUpper(sql);
        int createPos = upper.indexOf("CREATE TABLE");
        if (createPos < 0) return;
        int open = sql.indexOf('(', createPos);
        if (open < 0) return;
        int bodyStart = open + 1;
        int depth = 1;
        boolean inIdent = false;
        int bodyEnd = -1;
        for (int i = bodyStart; i < sql.length(); i++) {
            char ch = sql.charAt(i);
            if (ch == '`') {
                inIdent = !inIdent;
            } else if (ch == '(' && !inIdent) {
                depth++;
            } else if (ch == ')' && !inIdent) {
                depth--;
                if (depth == 0) {
                    bodyEnd = i;
                    break;
                }
            }
        }
        if (bodyEnd < 0) return;
        // ---- 收集列名字节数、主键列与索引清单 ----
        Map<String, Integer> columnBytes = new LinkedHashMap<>();
        List<String> pkColumns = new ArrayList<>();
        List<List<String>> indexes = new ArrayList<>();
        for (String raw : splitTopLevel(sql.substring(bodyStart, bodyEnd))) {
            String def = raw.trim();
            if (def.isEmpty()) continue;
            String defUpper = unquotedUpper(def);
            String first = def.split("\\s+")[0];
            String column = unquoteIdent(first);
            if (defUpper.startsWith("PRIMARY KEY ")) {
                pkColumns.addAll(parenColumns(def));
                continue;
            }
            if (defUpper.startsWith("KEY ") || defUpper.startsWith("INDEX ")
                    || defUpper.startsWith("UNIQUE KEY ") || defUpper.startsWith("UNIQUE INDEX ")) {
                indexes.add(parenColumns(def));
                continue;
            }
            if (column.isEmpty()) continue;
            columnBytes.put(column, estimateDefinitionBytes(def));
            if (defUpper.contains("PRIMARY KEY")) {
                pkColumns.add(column);
            }
            if (defUpper.startsWith("UNIQUE ")) {
                indexes.add(List.of(column));
            }
        }
        int pkBytes = 0;
        for (String col : pkColumns) {
            pkBytes += columnBytes.getOrDefault(col, 0);
        }
        // ---- 逐条索引核算键长 ----
        for (List<String> cols : indexes) {
            int[] widths = new int[cols.size()];
            for (int i = 0; i < cols.size(); i++) {
                widths[i] = columnBytes.getOrDefault(cols.get(i), 0);
            }
            checkIndexBudget(indexBytes(widths, pkBytes));
        }
    }
}
