package com.qiheng.erp.ai.capability.knowledge.metric;

import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDependency;
import com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 指标知识内容可见性守卫。
 *
 * <p>所有输出到模型的描述、公式、要求、依赖名称与取数说明都经过这里，按可见表和可见列组合判断，
 * 无法证明归属的裸列或物理标识按受限处理，避免通过标题、公式或提示文本泄露隐藏字段。</p>
 */
public final class MetricContentGuard {

    private static final Pattern QUALIFIED = Pattern.compile(
            "`?([A-Za-z_][A-Za-z0-9_]*)`?\\s*\\.\\s*`?([A-Za-z_][A-Za-z0-9_]*)`?");
    private static final Pattern WORD = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");
    private static final Pattern VERSION_TOKEN = Pattern.compile("(?i)v\\d+");
    private static final Pattern SINGLE_LETTER = Pattern.compile("[A-Za-z]");
    private static final Pattern SOURCE_TYPE_ENUM_PREFIX = Pattern.compile("(?i).*\\bsource_type\\s*=\\s*['\"]?\\s*$", Pattern.DOTALL);
    private static final Set<String> SQL_KEYWORDS = Set.of(
            "max", "min", "sum", "avg", "count", "distinct", "case", "when", "then", "else", "end",
            "and", "or", "not", "null", "is", "in", "as", "on", "by", "group", "order", "where",
            "left", "join", "date", "from", "select", "coalesce", "if", "true", "false", "over",
            "partition", "limit", "sql");
    /** 目录中已确认的业务大写词/枚举值，避免把业务字样误当物理字段，同时拒绝未知大写标识。 */
    private static final Set<String> BUSINESS_TOKENS = Set.of(
            "APPROVED", "CANCELLED", "CONFIRMED", "DATE", "INBOUND_DONE", "OUTBOUND_DONE",
            "PARTIAL_INBOUND", "PARTIAL_OUTBOUND", "PURCHASE_IN", "PURCHASE_RETURN", "READY",
            "SALES_ORDER", "SALES_OUT", "SALES_RETURN", "SUBMITTED", "W", "SKU", "MOQ", "ID");

    private final Set<String> visibleTables;
    private final Map<String, Set<String>> visibleColumns;
    private final Set<String> allVisibleColumns;
    private final boolean tableOnly;
    private final Set<String> catalogTables;
    private final Set<String> catalogColumns;
    private final boolean catalogValidation;

    private MetricContentGuard(Set<String> visibleTables, Map<String, Set<String>> visibleColumns) {
        this(visibleTables, visibleColumns, false);
    }

    private MetricContentGuard(Set<String> visibleTables, Map<String, Set<String>> visibleColumns, boolean tableOnly) {
        this(visibleTables, visibleColumns, tableOnly, Set.of(), Set.of(), false);
    }

    private MetricContentGuard(Set<String> visibleTables, Map<String, Set<String>> visibleColumns, boolean tableOnly,
                               Set<String> catalogTables, Set<String> catalogColumns, boolean catalogValidation) {
        this.visibleTables = visibleTables;
        this.visibleColumns = visibleColumns;
        this.tableOnly = tableOnly;
        this.catalogTables = Set.copyOf(normalizeTables(catalogTables));
        this.catalogColumns = Set.copyOf(normalizeTables(catalogColumns));
        this.catalogValidation = catalogValidation;
        Set<String> all = new LinkedHashSet<>();
        for (Set<String> columns : visibleColumns.values()) {
            all.addAll(columns);
        }
        this.allVisibleColumns = Set.copyOf(all);
    }

    /** 构建仅按表授权的守卫，调用方须先核对指标的依赖声明。 */ public static MetricContentGuard forTables(Set<String> authorizedTables) {
        return forTables(authorizedTables, Map.of());
    }
 public static MetricContentGuard forTables(Set<String> authorizedTables, Map<String, Set<String>> authorizedColumns) {
        MetricContentGuard guard = from(authorizedTables, authorizedColumns);
        return new MetricContentGuard(guard.visibleTables, guard.visibleColumns, true);
    }

    /** 全目录仅用于内容归属校验，用户权限仍由 authorizedTables 决定。 */ public static MetricContentGuard forTables(Set<String> authorizedTables, Map<String, Set<String>> authorizedColumns,
                                        Set<String> catalogTables, Set<String> catalogColumns) {
        MetricContentGuard guard = from(authorizedTables, authorizedColumns);
        return new MetricContentGuard(guard.visibleTables, guard.visibleColumns, true,
                catalogTables, catalogColumns, true);
    }
 public boolean tableOnly() {
        return tableOnly;
    }
 public static MetricContentGuard from(Set<String> authorizedTables, Map<String, Set<String>> authorizedColumns) {
        Set<String> tables = new LinkedHashSet<>();
        if (authorizedTables != null) {
            for (String table : authorizedTables) {
                if (table != null && !table.isBlank()) {
                    tables.add(normalize(table));
                }
            }
        }
        Map<String, Set<String>> columns = new HashMap<>();
        if (authorizedColumns != null) {
            for (Map.Entry<String, Set<String>> entry : authorizedColumns.entrySet()) {
                if (entry.getKey() == null || entry.getKey().isBlank()) {
                    continue;
                }
                String table = normalize(entry.getKey());
                if (!tables.contains(table)) {
                    continue;
                }
                Set<String> names = new LinkedHashSet<>();
                if (entry.getValue() != null) {
                    for (String column : entry.getValue()) {
                        if (column != null && !column.isBlank()) {
                            names.add(normalize(column));
                        }
                    }
                }
                columns.put(table, Set.copyOf(names));
            }
        }
        // null/空列映射按 fail-closed 处理，不因缺少列配置放开字段。
        return new MetricContentGuard(Set.copyOf(tables), Map.copyOf(columns));
    }
 public static MetricContentGuard from(AuthorizedSchemaSnapshot snapshot) {
        if (snapshot == null) {
            return from(Set.of(), Map.of());
        }
        Map<String, Set<String>> columns = new HashMap<>();
        for (String table : snapshot.tableNames()) {
            Set<String> names = new LinkedHashSet<>();
            for (String column : snapshot.columnNames(table)) {
                if (column != null && !column.isBlank()) {
                    names.add(normalize(column));
                }
            }
            columns.put(normalize(table), Set.copyOf(names));
        }
        return from(snapshot.tableNames(), columns);
    }
 public boolean hasVisibleTable(String table) {
        return table != null && visibleTables.contains(normalize(table));
    }
 public boolean hasVisibleColumn(String table, String column) {
        if (table == null || column == null) {
            return false;
        }
        return visibleColumns.getOrDefault(normalize(table), Set.of()).contains(normalize(column));
    }

    /**
     * 校验一段待渲染文本。
     *
     * @param declaredTables 该片段声明依赖的表；公式、描述、要求使用指标全部声明表
     * @return 校验结果
     */ public CheckedText checkText(String text, Collection<String> declaredTables) {
        if (text == null || text.isBlank()) {
            return new CheckedText(text == null ? "" : text, true, false);
        }
        Set<String> declared = normalizeTables(declaredTables);
        if (tableOnly) {
            if (declaredTables != null && declaredTables.stream().anyMatch(table -> table == null || table.isBlank())) {
                return CheckedText.restricted(text);
            }
            if (!visibleTables.containsAll(declared)) {
                return CheckedText.restricted(text);
            }
            Matcher references = QUALIFIED.matcher(text);
            while (references.find()) {
                // 只验证表归属，不检查字段权限，防止内容漏填依赖表导致越权。
                if (!declared.contains(normalize(references.group(1)))) {
                    return CheckedText.restricted(text);
                }
            }
            if (catalogValidation) {
                Matcher tableMentions = WORD.matcher(text);
                while (tableMentions.find()) {
                    String raw = tableMentions.group();
                    String table = normalize(raw);
                    boolean sourceTypeEnum = "SALES_ORDER".equals(raw)
                            && SOURCE_TYPE_ENUM_PREFIX.matcher(text.substring(0, tableMentions.start())).matches();
                    if (catalogTables.contains(table) && !declared.contains(table) && !sourceTypeEnum) {
                        return CheckedText.restricted(text);
                    }
                }
            }
            if (declared.isEmpty()) {
                Matcher words = WORD.matcher(text);
                while (words.find()) {
                    String token = words.group();
                    if (!BUSINESS_TOKENS.contains(token) && !VERSION_TOKEN.matcher(token).matches()
                            && !SINGLE_LETTER.matcher(token).matches()
                            && !SQL_KEYWORDS.contains(normalize(token))) {
                        return CheckedText.restricted(text);
                    }
                }
            }
            if (catalogValidation && !declared.isEmpty()) {
                if (!catalogTables.containsAll(declared)) {
                    return CheckedText.restricted(text);
                }
                Matcher identifiers = WORD.matcher(text);
                while (identifiers.find()) {
                    String raw = identifiers.group();
                    String token = normalize(raw);
                    if (BUSINESS_TOKENS.contains(raw) || VERSION_TOKEN.matcher(raw).matches()
                            || SINGLE_LETTER.matcher(raw).matches() || SQL_KEYWORDS.contains(token)) {
                        continue;
                    }
                    if (catalogTables.contains(token)) {
                        if (!declared.contains(token)) {
                            return CheckedText.restricted(text);
                        }
                    } else if (!catalogColumns.contains(token)) {
                        // 未登记的标识符无法证明属于已授权表，应先核对指标内容。
                        return CheckedText.restricted(text);
                    }
                }
            }
            return new CheckedText(text, true, false);
        }
        Matcher qualified = QUALIFIED.matcher(text);
        StringBuffer remaining = new StringBuffer();
        while (qualified.find()) {
            String table = normalize(qualified.group(1));
            String column = normalize(qualified.group(2));
            if (!declared.contains(table) || !hasVisibleTable(table) || !hasVisibleColumn(table, column)) {
                return CheckedText.restricted(text);
            }
            // 已核验的限定名不再参与裸标识扫描。
            qualified.appendReplacement(remaining, " ");
        }
        qualified.appendTail(remaining);
        Matcher word = WORD.matcher(remaining.toString());
        while (word.find()) {
            String raw = word.group();
            String token = normalize(raw);
            if (BUSINESS_TOKENS.contains(raw) || VERSION_TOKEN.matcher(raw).matches()
                    || SINGLE_LETTER.matcher(raw).matches()) {
                continue;
            }
            if (visibleTables.contains(token)) {
                if (!declared.contains(token)) {
                    return CheckedText.restricted(text);
                }
                continue;
            }
            if (allVisibleColumns.contains(token)) {
                List<String> owners = new ArrayList<>();
                for (String table : declared) {
                    if (visibleColumns.getOrDefault(table, Set.of()).contains(token)) {
                        owners.add(table);
                    }
                }
                if (owners.size() != 1) {
                    return CheckedText.restricted(text);
                }
                continue;
            }
            if (SQL_KEYWORDS.contains(token)) {
                continue;
            }
            // 未在授权表列或已确认业务词白名单中的英文标识一律 fail-closed，
            // 防止通过大写/混合大小写或蛇形隐藏字段绕过可见性检查。
            if (hasLetter(raw)) {
                return CheckedText.restricted(text);
            }
        }
        return new CheckedText(text, true, false);
    }

    /** 判断文本是否仍包含授权表名、列名或限定名，供 MAIN 业务视图去除物理标识。 */ public boolean containsPhysicalReference(String text) {
        if (text == null || text.isBlank()) {
            return false;
        }
        Matcher qualified = QUALIFIED.matcher(text);
        if (qualified.find()) {
            return true;
        }
        Matcher word = WORD.matcher(text);
        while (word.find()) {
            String token = normalize(word.group());
            if (visibleTables.contains(token) || allVisibleColumns.contains(token)) {
                return true;
            }
        }
        return false;
    }
 public boolean canUseDependency(MetricDependency dependency) {
        if (dependency == null) {
            return false;
        }
        if (tableOnly && dependency.tables() != null
                && dependency.tables().stream().anyMatch(table -> table == null || table.isBlank())) {
            return false;
        }
        Set<String> tables = normalizeTables(dependency.tables());
        for (String table : tables) {
            if (!visibleTables.contains(table)) {
                return false;
            }
        }
        return checkText(dependency.name(), tables).safe()
                && checkText(dependency.acquisition(), tables).safe();
    }
 public String safeLabel(String text, Collection<String> declaredTables, String fallback) {
        CheckedText checked = checkText(text, declaredTables);
        if (!checked.safe()) {
            return fallback;
        }
        return checked.text() == null ? fallback : checked.text();
    }

    private static boolean hasLetter(String raw) {
        if (raw == null) {
            return false;
        }
        for (int index = 0; index < raw.length(); index++) {
            if (Character.isLetter(raw.charAt(index))) {
                return true;
            }
        }
        return false;
    }

    private static Set<String> normalizeTables(Collection<String> tables) {
        Set<String> result = new LinkedHashSet<>();
        if (tables != null) {
            for (String table : tables) {
                if (table != null && !table.isBlank()) {
                    result.add(normalize(table));
                }
            }
        }
        return result;
    }

    private static String normalize(String value) {
        return value.trim().toLowerCase(Locale.ROOT);
    }
 public record CheckedText(String text, boolean safe, boolean restricted) {
        static CheckedText restricted(String original) {
            return new CheckedText(original, false, true);
        }

        boolean blank() {
            return text == null || text.isBlank();
        }
    }
}
