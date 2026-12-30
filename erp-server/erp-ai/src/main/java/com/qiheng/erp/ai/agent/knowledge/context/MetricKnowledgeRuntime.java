package com.qiheng.erp.ai.agent.knowledge.context;

import com.qiheng.erp.ai.agent.knowledge.renderer.MetricKnowledgeRenderer;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.qiheng.erp.ai.capability.knowledge.common.model.KnowledgeOmissionHint;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 服务端可信的指标知识运行上下文。
 *
 * <p>不属于 State 持久化内容；State 只保存 {@code metricContext} Map。该对象放入运行配置
 * metadata，供模型调用前渲染和跨智能体工具上下文传递，模型无法自行修改。</p>
 */
public final class MetricKnowledgeRuntime {

    public static final String METADATA_KEY = "metricKnowledgeContext";
    public static final String STATE_KEY = "metricContext";
    public static final String AGENT_MAIN = "MAIN";
    public static final String AGENT_ANALYSIS = "ANALYSIS";
    public static final String AGENT_SQL = "SQL";

    private final String agentType;
    private final Map<Long, MetricDefinition> definitions;
    private final Set<String> authorizedTables;
    private final Map<String, Set<String>> authorizedColumns;
    private final int maxContextTokens;
    private final int overflowTokens;
    private final List<String> notices;
    private final boolean stateReplace;
    private final Set<Long> addedIds;
    private final boolean tableOnlyAuthorization;
    private final Set<String> catalogTables;
    private final Set<String> catalogColumns;
    private final List<KnowledgeOmissionHint> omittedHints;
    private final Map<Long, Integer> toolShownVersions = new LinkedHashMap<>();
    private volatile MetricKnowledgeRenderer.Rendered rendered;

    public MetricKnowledgeRuntime(String agentType, Map<Long, MetricDefinition> definitions,
                                  Set<String> authorizedTables, int maxContextTokens) {
        this(agentType, definitions, authorizedTables, maxContextTokens, List.of());
    }

    /**
     * 创建仅按可见表限制的运行时上下文；无列清单时用于兼容测试或未接入 Schema 的场景。
     *
     * @param notices 需要模型在回答前显式处理的提示，如指标版本变化、口径冲突或缺少可信定义
     */
    public MetricKnowledgeRuntime(String agentType, Map<Long, MetricDefinition> definitions,
                                  Set<String> authorizedTables, int maxContextTokens, List<String> notices) {
        this(agentType, definitions, authorizedTables, null, maxContextTokens, 0, notices, true);
    }

    /** 使用完整授权快照创建运行时上下文，依赖渲染同时按可见表和可见列过滤。 */
    public MetricKnowledgeRuntime(String agentType, Map<Long, MetricDefinition> definitions,
                                  AuthorizedSchemaSnapshot snapshot, int maxContextTokens, List<String> notices) {
        this(agentType, definitions, snapshot, maxContextTokens, 0, notices, true);
    }

    /** 携带末块宽限和状态替换标记的完整运行时构造入口。 */
    public MetricKnowledgeRuntime(String agentType, Map<Long, MetricDefinition> definitions,
                                  AuthorizedSchemaSnapshot snapshot, int maxContextTokens, int overflowTokens,
                                  List<String> notices, boolean stateReplace) {
        this(agentType, definitions, snapshot, maxContextTokens, overflowTokens, notices, stateReplace, Set.of());
    }

    /** 使用本轮实际写入的 ID 区分新旧指标。 */
    public MetricKnowledgeRuntime(String agentType, Map<Long, MetricDefinition> definitions,
                                  AuthorizedSchemaSnapshot snapshot, int maxContextTokens, int overflowTokens,
                                  List<String> notices, boolean stateReplace, Set<Long> addedIds) {
        this(agentType, definitions, snapshot, maxContextTokens, overflowTokens, notices, stateReplace,
                addedIds, false);
    }

    public MetricKnowledgeRuntime(String agentType, Map<Long, MetricDefinition> definitions,
                                  AuthorizedSchemaSnapshot snapshot, int maxContextTokens, int overflowTokens,
                                  List<String> notices, boolean stateReplace, Set<Long> addedIds,
                                  boolean tableOnlyAuthorization) {
        this(agentType, definitions, snapshot, maxContextTokens, overflowTokens, notices, stateReplace, addedIds,
                tableOnlyAuthorization, null);
    }

    /** 全目录只用于检查内容声明，授权范围始终来自用户快照。 */
    public MetricKnowledgeRuntime(String agentType, Map<Long, MetricDefinition> definitions,
                                  AuthorizedSchemaSnapshot snapshot, int maxContextTokens, int overflowTokens,
                                  List<String> notices, boolean stateReplace, Set<Long> addedIds,
                                  boolean tableOnlyAuthorization, AuthorizedSchemaSnapshot catalog) {
        this(agentType, definitions, snapshot, maxContextTokens, overflowTokens, notices, stateReplace, addedIds,
                tableOnlyAuthorization, catalog, List.of());
    }

    /** 携带因预算省略的指标提示列表；提示只含 ID/名称/版本，不含正文。 */
    public MetricKnowledgeRuntime(String agentType, Map<Long, MetricDefinition> definitions,
                                  AuthorizedSchemaSnapshot snapshot, int maxContextTokens, int overflowTokens,
                                  List<String> notices, boolean stateReplace, Set<Long> addedIds,
                                  boolean tableOnlyAuthorization, AuthorizedSchemaSnapshot catalog,
                                  List<KnowledgeOmissionHint> omittedHints) {
        this(agentType, definitions, snapshot == null ? Set.of() : snapshot.tableNames(),
                snapshot == null ? Map.of() : columnsOf(snapshot), maxContextTokens, overflowTokens, notices,
                stateReplace, addedIds, tableOnlyAuthorization,
                catalog == null ? null : catalog.tableNames(), catalog == null ? null : catalog.allColumnNames(),
                omittedHints);
    }

    private MetricKnowledgeRuntime(String agentType, Map<Long, MetricDefinition> definitions,
                                  Set<String> authorizedTables, Map<String, Set<String>> authorizedColumns,
                                  int maxContextTokens, int overflowTokens, List<String> notices,
                                  boolean stateReplace) {
        this(agentType, definitions, authorizedTables, authorizedColumns, maxContextTokens, overflowTokens,
                notices, stateReplace, Set.of(), false, null, null);
    }

    private MetricKnowledgeRuntime(String agentType, Map<Long, MetricDefinition> definitions,
                                  Set<String> authorizedTables, Map<String, Set<String>> authorizedColumns,
                                  int maxContextTokens, int overflowTokens, List<String> notices,
                                  boolean stateReplace, Set<Long> addedIds, boolean tableOnlyAuthorization,
                                  Set<String> catalogTables, Set<String> catalogColumns) {
        this(agentType, definitions, authorizedTables, authorizedColumns, maxContextTokens, overflowTokens,
                notices, stateReplace, addedIds, tableOnlyAuthorization, catalogTables, catalogColumns, List.of());
    }

    private MetricKnowledgeRuntime(String agentType, Map<Long, MetricDefinition> definitions,
                                  Set<String> authorizedTables, Map<String, Set<String>> authorizedColumns,
                                  int maxContextTokens, int overflowTokens, List<String> notices,
                                  boolean stateReplace, Set<Long> addedIds, boolean tableOnlyAuthorization,
                                  Set<String> catalogTables, Set<String> catalogColumns,
                                  List<KnowledgeOmissionHint> omittedHints) {
        this.agentType = agentType == null || agentType.isBlank() ? AGENT_MAIN : agentType.trim();
        this.definitions = sorted(definitions);
        // null 或空授权均按无可见表处理，禁止退化为不过滤。
        Set<String> normalizedTables = new LinkedHashSet<>();
        if (authorizedTables != null) {
            for (String table : authorizedTables) {
                if (table != null && !table.isBlank()) {
                    normalizedTables.add(table.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        this.authorizedTables = Set.copyOf(normalizedTables);
        this.authorizedColumns = authorizedColumns == null ? null : copyColumns(authorizedColumns);
        this.maxContextTokens = Math.max(1, maxContextTokens);
        this.overflowTokens = Math.max(0, overflowTokens);
        this.notices = notices == null ? List.of() : List.copyOf(notices);
        this.stateReplace = stateReplace;
        this.addedIds = addedIds == null ? Set.of() : Set.copyOf(addedIds);
        this.tableOnlyAuthorization = tableOnlyAuthorization;
        this.catalogTables = catalogTables == null ? null : Set.copyOf(catalogTables);
        this.catalogColumns = catalogColumns == null ? null : Set.copyOf(catalogColumns);
        this.omittedHints = omittedHints == null ? List.of() : List.copyOf(omittedHints);
    }

    private static Map<String, Set<String>> columnsOf(AuthorizedSchemaSnapshot snapshot) {
        Map<String, Set<String>> columns = new LinkedHashMap<>();
        for (String table : snapshot.tableNames()) {
            Set<String> names = new LinkedHashSet<>();
            for (String column : snapshot.columnNames(table)) {
                if (column != null && !column.isBlank()) {
                    names.add(column.trim().toLowerCase(Locale.ROOT));
                }
            }
            columns.put(table.toLowerCase(Locale.ROOT), Set.copyOf(names));
        }
        return columns;
    }

    private static Map<String, Set<String>> copyColumns(Map<String, Set<String>> source) {
        Map<String, Set<String>> copy = new LinkedHashMap<>();
        source.forEach((table, columns) -> {
            Set<String> names = new LinkedHashSet<>();
            if (columns != null) {
                columns.stream().filter(name -> name != null && !name.isBlank())
                        .map(name -> name.trim().toLowerCase(Locale.ROOT)).forEach(names::add);
            }
            copy.put(table.trim().toLowerCase(Locale.ROOT), Set.copyOf(names));
        });
        return Collections.unmodifiableMap(copy);
    }

    public String agentType() {
        return agentType;
    }

    public Map<Long, MetricDefinition> definitions() {
        return definitions;
    }

    /** 可见表集合；空集合表示无可见表，渲染时不泄露依赖。 */
    public Set<String> authorizedTables() {
        return authorizedTables;
    }

    /** 可见列清单；null 表示调用方未提供列级信息，仅按表限制。 */
    public Map<String, Set<String>> authorizedColumns() {
        return authorizedColumns;
    }

    public List<KnowledgeOmissionHint> omittedHints() {
        return omittedHints;
    }

    public int maxContextTokens() {
        return maxContextTokens;
    }

    /** 最后一个完整指标允许超过正常预算的 token 数。 */
    public int overflowTokens() {
        return overflowTokens;
    }

    /** 本轮是否允许用 runtime 定义替换会话 State；历史复核失败/准备超时等未核实场景为 false。 */
    public boolean stateReplace() {
        return stateReplace;
    }

    /** 需要在回答前向用户说明或澄清的提示。 */
    public List<String> notices() {
        return notices;
    }

    /** 按当前智能体类型渲染并缓存；同一轮 ReAct 循环复用同一份知识区。 */
    public MetricKnowledgeRenderer.Rendered rendered() {
        MetricKnowledgeRenderer.Rendered value = rendered;
        if (value == null) {
            value = MetricKnowledgeRenderer.render(agentType, definitions, authorizedTables, authorizedColumns,
                    maxContextTokens, overflowTokens, notices, addedIds, tableOnlyAuthorization,
                    catalogTables, catalogColumns, omittedHints);
            rendered = value;
        }
        return value;
    }

    /** 当前智能体实际可见的指标 ID 与版本（System 已展示正文 + 本请求工具已展示）。 */
    public synchronized Map<Long, Integer> visibleVersions() {
        Map<Long, Integer> visible = new LinkedHashMap<>();
        for (Long id : rendered().includedIds()) {
            MetricDefinition definition = definitions.get(id);
            if (definition != null) {
                visible.put(id, definition.version());
            }
        }
        toolShownVersions.forEach(visible::putIfAbsent);
        return Collections.unmodifiableMap(visible);
    }

    /** 记录本请求工具正文已展示的指标版本；不写共享 Map。 */
    public synchronized void markToolShown(Map<Long, Integer> shownVersions) {
        if (shownVersions != null && !shownVersions.isEmpty()) {
            toolShownVersions.putAll(shownVersions);
            this.rendered = null;
        }
    }

    /** 工具消息被历史压缩后可再次检索已展示知识。 */
    public synchronized void clearToolShown() {
        if (!toolShownVersions.isEmpty()) {
            toolShownVersions.clear();
            this.rendered = null;
        }
    }

    /** 同一份指标定义切换使用方模板，不改变原始 Map。 */
    public MetricKnowledgeRuntime forAgent(String targetAgentType) {
        return new MetricKnowledgeRuntime(targetAgentType, definitions, authorizedTables, authorizedColumns,
                maxContextTokens, overflowTokens, notices, stateReplace, addedIds, tableOnlyAuthorization,
                catalogTables, catalogColumns, omittedHints);
    }

    /** 保持当前使用方模板，用 SQL 子图当前授权快照过滤未授权表依赖。 */
    public MetricKnowledgeRuntime withAuthorizedTables(Set<String> tables) {
        Set<String> intersection = intersectTables(tables);
        Map<String, Set<String>> columns = authorizedColumns == null ? null : new LinkedHashMap<>();
        if (columns != null) {
            for (String table : intersection) {
                columns.put(table, authorizedColumns.getOrDefault(table, Set.of()));
            }
        }
        return new MetricKnowledgeRuntime(agentType, definitions, intersection, columns, maxContextTokens,
                overflowTokens, notices, stateReplace, addedIds, tableOnlyAuthorization, catalogTables, catalogColumns,
                omittedHints);
    }

    /** 保持当前使用方模板，用 SQL 子图当前授权快照的表和列过滤依赖说明。 */
    public MetricKnowledgeRuntime withAuthorizedSchema(AuthorizedSchemaSnapshot snapshot) {
        Set<String> intersection = intersectTables(snapshot == null ? Set.of() : snapshot.tableNames());
        Map<String, Set<String>> columns = new LinkedHashMap<>();
        Map<String, Set<String>> snapshotColumns = snapshot == null ? Map.of() : columnsOf(snapshot);
        for (String table : intersection) {
            Set<String> names = new LinkedHashSet<>(snapshotColumns.getOrDefault(table, Set.of()));
            if (authorizedColumns != null) {
                names.retainAll(authorizedColumns.getOrDefault(table, Set.of()));
            }
            columns.put(table, names);
        }
        return new MetricKnowledgeRuntime(agentType, definitions, intersection, columns, maxContextTokens,
                overflowTokens, notices, stateReplace, addedIds, tableOnlyAuthorization, catalogTables, catalogColumns,
                omittedHints);
    }

    private Set<String> intersectTables(Set<String> tables) {
        Set<String> intersection = new LinkedHashSet<>();
        if (tables != null) {
            for (String table : tables) {
                if (table != null && authorizedTables.contains(table.trim().toLowerCase(Locale.ROOT))) {
                    intersection.add(table.trim().toLowerCase(Locale.ROOT));
                }
            }
        }
        return intersection;
    }

    /** 降级用空运行时；没有指标时渲染结果为空，不占用上下文预算。 */
    public static MetricKnowledgeRuntime empty(String agentType) {
        return new MetricKnowledgeRuntime(agentType, Map.of(), Set.of(), 1);
    }

    /** 历史复核/准备不可用时禁止替换已有 State，避免把暂时故障持久化成永久清空。 */
    public static MetricKnowledgeRuntime unavailable(String agentType, List<String> notices) {
        // 无指标定义但必须保留简短降级提示，给提示留出基本渲染额度。
        return new MetricKnowledgeRuntime(agentType, Map.of(), Set.of(), null, 512, 0, notices, false);
    }

    /** 由业务层准备结果构建主智能体视图；运行时对象不进入业务层。 */
    public static MetricKnowledgeRuntime from(com.qiheng.erp.ai.capability.knowledge.metric.MetricTurnResult result) {
        if (result == null) {
            return null;
        }
        return new MetricKnowledgeRuntime(AGENT_MAIN, result.metricContext(), result.authorizedSchema(),
                result.maxContextTokens(), result.overflowTokens(), result.notices(), result.stateReplace(),
                result.addedIds(), result.tableOnlyAuthorization(), result.catalog());
    }

    /** 由准入结果构建运行时，携带实际展示的省略提示列表。 */
    public MetricKnowledgeRuntime withOmittedHints(List<KnowledgeOmissionHint> hints) {
        return new MetricKnowledgeRuntime(agentType, definitions, authorizedTables, authorizedColumns,
                maxContextTokens, overflowTokens, notices, stateReplace, addedIds, tableOnlyAuthorization,
                catalogTables, catalogColumns, hints);
    }

    /** 从运行配置读取可信指标上下文；不存在返回 null。 */
    public static MetricKnowledgeRuntime fromConfig(RunnableConfig config) {
        if (config == null) {
            return null;
        }
        Object value = config.metadata(METADATA_KEY).orElse(null);
        return value instanceof MetricKnowledgeRuntime runtime ? runtime : null;
    }

    /** 当前配置中知识区估算 token 数；未启用时返回 0。 */
    public static int tokensFromConfig(RunnableConfig config) {
        MetricKnowledgeRuntime runtime = fromConfig(config);
        return runtime == null ? 0 : runtime.rendered().tokens();
    }

    public static Map<Long, MetricDefinition> sorted(Map<Long, MetricDefinition> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<Long, MetricDefinition> ordered = new TreeMap<>();
        for (Map.Entry<Long, MetricDefinition> entry : source.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                ordered.put(entry.getKey(), entry.getValue());
            }
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(ordered));
    }
}
