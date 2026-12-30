package com.qiheng.erp.ai.agent.knowledge.renderer;

import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricContentGuard;
import com.qiheng.erp.ai.capability.knowledge.common.model.KnowledgeOmissionHint;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDependency;
import com.qiheng.erp.ai.shared.text.TokenEstimator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 按使用方模板渲染唯一指标知识区；只输出经过授权校验的完整语义块，超出预算时整块省略并提示。
 */
public final class MetricKnowledgeRenderer {

    public static final String MARKER = "【指标知识】";

    private MetricKnowledgeRenderer() {
    }

    /** 渲染结果及预算使用情况。 */
    public record Rendered(String text, int tokens, List<Long> includedIds, List<Long> omittedIds,
                           List<Long> restrictedIds, boolean overflowUsed, List<Long> listedHintIds) {
        public Rendered {
            text = text == null ? "" : text;
            includedIds = includedIds == null ? List.of() : List.copyOf(includedIds);
            omittedIds = omittedIds == null ? List.of() : List.copyOf(omittedIds);
            restrictedIds = restrictedIds == null ? List.of() : List.copyOf(restrictedIds);
            listedHintIds = listedHintIds == null ? List.of() : List.copyOf(listedHintIds);
        }

        /** 兼容旧构造方的四字段版本。 */
        public Rendered(String text, int tokens, List<Long> includedIds, List<Long> omittedIds) {
            this(text, tokens, includedIds, omittedIds, List.of(), false, List.of());
        }

        /** 兼容旧构造方的六字段版本。 */
        public Rendered(String text, int tokens, List<Long> includedIds, List<Long> omittedIds,
                        List<Long> restrictedIds, boolean overflowUsed) {
            this(text, tokens, includedIds, omittedIds, restrictedIds, overflowUsed, List.of());
        }
    }

    public static Rendered render(String agentType, Map<Long, MetricDefinition> definitions,
                                  Set<String> authorizedTables, int maxContextTokens) {
        return render(agentType, definitions, authorizedTables, null, maxContextTokens, 0, List.of());
    }

    public static Rendered render(String agentType, Map<Long, MetricDefinition> definitions,
                                  Set<String> authorizedTables, int maxContextTokens, List<String> notices) {
        return render(agentType, definitions, authorizedTables, null, maxContextTokens, 0, notices);
    }

    public static Rendered render(String agentType, Map<Long, MetricDefinition> definitions,
                                  Set<String> authorizedTables, Map<String, Set<String>> authorizedColumns,
                                  int maxContextTokens, List<String> notices) {
        return render(agentType, definitions, authorizedTables, authorizedColumns, maxContextTokens, 0, notices);
    }

    /**
     * 渲染指标知识区。
     *
     * @param authorizedColumns 可见表到可见列集合；null 或空按 fail-closed 处理
     * @param maxContextTokens 正常预算 B
     * @param overflowTokens 最后一个完整指标允许的超额 G，0 表示严格边界
     * @param notices 必须优先保留的当前轮提示
     */
    public static Rendered render(String agentType, Map<Long, MetricDefinition> definitions,
                                  Set<String> authorizedTables, Map<String, Set<String>> authorizedColumns,
                                  int maxContextTokens, int overflowTokens, List<String> notices) {
        return render(agentType, definitions, authorizedTables, authorizedColumns, maxContextTokens,
                overflowTokens, notices, null);
    }

    /** 本轮新增 ID 只影响文本分组，不改变会话中的完整定义。 */
    public static Rendered render(String agentType, Map<Long, MetricDefinition> definitions,
                                  Set<String> authorizedTables, Map<String, Set<String>> authorizedColumns,
                                  int maxContextTokens, int overflowTokens, List<String> notices, Set<Long> addedIds) {
        return render(agentType, definitions, authorizedTables, authorizedColumns, maxContextTokens,
                overflowTokens, notices, addedIds, false);
    }

    /** 表级模式应只在指标依赖表声明核验完成后开启。 */
    public static Rendered render(String agentType, Map<Long, MetricDefinition> definitions,
                                  Set<String> authorizedTables, Map<String, Set<String>> authorizedColumns,
                                  int maxContextTokens, int overflowTokens, List<String> notices, Set<Long> addedIds,
                                  boolean tableOnly) {
        return render(agentType, definitions, authorizedTables, authorizedColumns, maxContextTokens,
                overflowTokens, notices, addedIds, tableOnly, null, null);
    }

    public static Rendered render(String agentType, Map<Long, MetricDefinition> definitions,
                                  Set<String> authorizedTables, Map<String, Set<String>> authorizedColumns,
                                  int maxContextTokens, int overflowTokens, List<String> notices, Set<Long> addedIds,
                                  boolean tableOnly, Set<String> catalogTables, Set<String> catalogColumns) {
        return render(agentType, definitions, authorizedTables, authorizedColumns, maxContextTokens, overflowTokens,
                notices, addedIds, tableOnly, catalogTables, catalogColumns, List.of());
    }

    public static Rendered render(String agentType, Map<Long, MetricDefinition> definitions,
                                  Set<String> authorizedTables, Map<String, Set<String>> authorizedColumns,
                                  int maxContextTokens, int overflowTokens, List<String> notices, Set<Long> addedIds,
                                  boolean tableOnly, Set<String> catalogTables, Set<String> catalogColumns,
                                  List<KnowledgeOmissionHint> omittedHints) {
        List<KnowledgeOmissionHint> hints = cleanHints(omittedHints);
        if (tableOnly && (catalogTables == null || catalogTables.isEmpty() || catalogColumns == null)) {
            String notice = "【指标知识】暂时无法核实指标数据范围。";
            int tokens = TokenEstimator.estimate(notice);
            if (tokens > safeAdd(Math.max(1, maxContextTokens), Math.max(0, overflowTokens))) {
                return new Rendered("", 0, List.of(), List.of(), List.of(), false);
            }
            return new Rendered(notice, tokens, List.of(), List.of(), List.of(), false);
        }
        String agent = normalizeAgent(agentType);
        String header = header(agent);
        int budget = Math.max(1, maxContextTokens);
        int overflow = Math.max(0, overflowTokens);
        MetricContentGuard guard = tableOnly
                ? (catalogTables == null ? MetricContentGuard.forTables(authorizedTables, authorizedColumns)
                : MetricContentGuard.forTables(authorizedTables, authorizedColumns, catalogTables, catalogColumns))
                : MetricContentGuard.from(authorizedTables, authorizedColumns);
        List<String> effectiveNotices = new ArrayList<>();
        if (notices != null) {
            for (String notice : notices) {
                if (notice != null && !notice.isBlank()) {
                    String safe = guard.safeLabel(clean(notice), List.of(),
                            "当前轮提示因权限或口径限制未展开。");
                    if (safe != null && !safe.isBlank()) {
                        effectiveNotices.add(clean(safe));
                    }
                }
            }
        }
        Map<Long, MetricDefinition> ordered = MetricKnowledgeRuntime.sorted(definitions);
        if (ordered.isEmpty() && effectiveNotices.isEmpty() && hints.isEmpty()) {
            return new Rendered("", 0, List.of(), List.of(), List.of(), false);
        }
        List<Long> restrictedIds = new ArrayList<>();
        List<Block> blocks = new ArrayList<>();
        List<Map.Entry<Long, MetricDefinition>> entries = new ArrayList<>(ordered.entrySet());
        if (addedIds != null) {
            entries.sort(java.util.Comparator.comparing(entry -> addedIds.contains(entry.getKey())));
        }
        Boolean previousAdded = null;
        for (Map.Entry<Long, MetricDefinition> entry : entries) {
            RenderedBlock block = renderMetric(agent, entry.getValue(), guard);
            if (block.restricted()) {
                restrictedIds.add(entry.getKey());
            }
            String blockText = block.text();
            if (addedIds != null) {
                boolean added = addedIds.contains(entry.getKey());
                if (previousAdded == null || previousAdded != added) {
                    blockText = (added ? "【本轮新增指标知识】\n" : "【已有指标知识】\n") + blockText;
                    previousAdded = added;
                }
            }
            blocks.add(new Block(entry.getKey(), blockText));
        }
        appendConflictNotices(agent, ordered, guard, effectiveNotices);

        List<Block> accepted = new ArrayList<>();
        List<Long> included = new ArrayList<>();
        List<Long> omitted = new ArrayList<>();
        boolean overflowUsed = false;
        int stopIndex = blocks.size();
        for (int index = 0; index < blocks.size(); index++) {
            Block block = blocks.get(index);
            List<String> candidateBlocks = textBlocks(accepted);
            candidateBlocks.add(block.text());
            String candidate = compose(header, candidateBlocks, 0, effectiveNotices, hints);
            int tokens = TokenEstimator.estimate(candidate);
            if (tokens <= budget) {
                accepted.add(block);
                included.add(block.id());
                continue;
            }
            if (tokens <= safeAdd(budget, overflow)) {
                accepted.add(block);
                included.add(block.id());
                overflowUsed = true;
                stopIndex = index + 1;
                break;
            }
            stopIndex = index;
            break;
        }
        for (int index = stopIndex; index < blocks.size(); index++) {
            omitted.add(blocks.get(index).id());
        }
        String result = compose(header, textBlocks(accepted), omitted.size(), effectiveNotices, hints);
        int resultTokens = TokenEstimator.estimate(result);
        int hardLimit = safeAdd(budget, overflow);
        // 省略提示和本页提示同样占预算；按统一 B+G 重新核算并最多回退已加入的完整块。
        while (resultTokens > hardLimit && !accepted.isEmpty()) {
            Block removed = accepted.removeLast();
            included.remove(removed.id());
            omitted.add(0, removed.id());
            result = compose(header, textBlocks(accepted), omitted.size(), effectiveNotices, hints);
            resultTokens = TokenEstimator.estimate(result);
        }
        overflowUsed = resultTokens > budget;
        List<Long> listedHintIds = hints.stream().map(KnowledgeOmissionHint::id).toList();
        if (resultTokens > hardLimit) {
            // 不输出任何未验证公式；提示本身也超限时逐步丢弃提示，仍放不下则停止输出知识区。
            List<String> retainedNotices = new ArrayList<>(effectiveNotices);
            // 普通状态提示应先让位于权限、故障和口径限制。
            if (retainedNotices.remove("本轮未新增指标知识。")) {
                retainedNotices.add("本轮未新增指标知识。");
            }
            List<KnowledgeOmissionHint> retainedHints = new ArrayList<>(hints);
            String candidate = compose(header, List.of(), omitted.size(), retainedNotices, retainedHints);
            int tokens = TokenEstimator.estimate(candidate);
            while (tokens > hardLimit && !retainedHints.isEmpty()) {
                retainedHints.removeLast();
                candidate = compose(header, List.of(), omitted.size(), retainedNotices, retainedHints);
                tokens = TokenEstimator.estimate(candidate);
            }
            while (tokens > hardLimit && !retainedNotices.isEmpty()) {
                retainedNotices.removeLast();
                candidate = compose(header, List.of(), omitted.size(), retainedNotices, retainedHints);
                tokens = TokenEstimator.estimate(candidate);
            }
            if (tokens > hardLimit) {
                result = "";
                resultTokens = 0;
                listedHintIds = List.of();
            } else {
                result = candidate;
                resultTokens = tokens;
                listedHintIds = retainedHints.stream().map(KnowledgeOmissionHint::id).toList();
            }
            overflowUsed = resultTokens > budget;
        }
        return new Rendered(result, resultTokens, List.copyOf(included), List.copyOf(omitted),
                List.copyOf(restrictedIds), overflowUsed, listedHintIds);
    }

    private static List<String> textBlocks(List<Block> blocks) {
        List<String> texts = new ArrayList<>(blocks.size());
        for (Block block : blocks) {
            texts.add(block.text());
        }
        return texts;
    }

    private static String compose(String header, List<String> blocks, int omittedCount,
                                  List<String> notices, List<KnowledgeOmissionHint> hints) {
        StringBuilder text = new StringBuilder();
        if (!blocks.isEmpty()) {
            text.append(header);
            for (String block : blocks) {
                text.append('\n').append(block);
            }
        }
        if (omittedCount > 0) {
            if (!text.isEmpty()) {
                text.append('\n');
            } else {
                text.append(header).append('\n');
            }
            text.append("注意：本轮有 ").append(omittedCount)
                    .append(" 条指标因上下文限制未展开，不得推测其口径。");
        }
        if (hints != null && !hints.isEmpty()) {
            if (!text.isEmpty()) {
                text.append('\n');
            } else {
                text.append(header).append('\n');
            }
            text.append("【本轮未注入的指标知识】\n")
                    .append("以下指标已检索到，但由于指标知识上下文达到上限，未提供完整正文。\n");
            for (KnowledgeOmissionHint hint : hints) {
                text.append("ID ").append(hint.id()).append("：").append(hint.name()).append('\n');
            }
            text.append("如需查看，请调用 search_metric_knowledge，输入上述对应 ID。");
        }
        boolean noNewMetrics = notices.contains("本轮未新增指标知识。");
        List<String> actionableNotices = notices.stream()
                .filter(notice -> !"本轮未新增指标知识。".equals(notice)).toList();
        if (noNewMetrics) {
            if (!text.isEmpty()) {
                text.append('\n');
            }
            text.append("【本轮指标提示】本轮未新增指标知识。");
        }
        if (!actionableNotices.isEmpty()) {
            if (!text.isEmpty()) {
                text.append('\n');
            } else {
                text.append(header).append('\n');
            }
            text.append("注意：").append(String.join("；", actionableNotices))
                    .append("。回答前必须按上述提示处理，不得静默忽略。");
        }
        return text.toString();
    }

    private static RenderedBlock renderMetric(String agent, MetricDefinition definition, MetricContentGuard guard) {
        List<String> declaredTables = declaredTables(definition);
        // 表级模式要求业务描述、公式和要求先完成非物理化整理，取数细节留在依赖中。
        List<String> businessTables = guard.tableOnly() ? List.of() : declaredTables;
        boolean restricted = false;
        String name = guard.safeLabel(definition.name(), businessTables, "指标" + definition.id());
        String description = guard.checkText(definition.description(), businessTables).safe()
                ? clean(definition.description()) : "";
        if (description.isEmpty() && definition.description() != null && !definition.description().isBlank()) {
            restricted = true;
        }
        String formula = safeText(guard, definition.formula(), businessTables);
        boolean formulaRestricted = formula.isEmpty() && definition.formula() != null && !definition.formula().isBlank();
        restricted |= formulaRestricted;
        List<String> requirements = new ArrayList<>();
        for (String requirement : definition.requirements()) {
            if (requirement == null || requirement.isBlank()) {
                continue;
            }
            MetricContentGuard.CheckedText checked = guard.checkText(requirement, businessTables);
            if (checked.safe()) {
                String normalized = clean(checked.text());
                if (!normalized.isEmpty()) {
                    requirements.add(normalized);
                }
            } else {
                restricted = true;
            }
        }
        String unit = safeText(guard, definition.unit(), businessTables);
        if (unit.isEmpty() && definition.unit() != null && !definition.unit().isBlank()) {
            restricted = true;
        }
        List<MetricDependency> dependencies = definition.dependencies();
        boolean dependencyRestricted = false;
        for (MetricDependency dependency : dependencies) {
            if (!guard.canUseDependency(dependency)) {
                dependencyRestricted = true;
            }
        }
        restricted |= dependencyRestricted;
        if (MetricKnowledgeRuntime.AGENT_MAIN.equals(agent)) {
            // MAIN 视图不暴露表名和物理列名；已授权的物理取数细节仅交给分析与 SQL 视图。
            String mainName = guard.containsPhysicalReference(name) ? "指标" + definition.id() : name;
            String mainDescription = stripPhysicalSegments(guard, description);
            String mainFormula = formula;
            boolean physicalFormulaOmitted = false;
            if (!mainFormula.isBlank() && guard.containsPhysicalReference(mainFormula)) {
                mainFormula = "";
                physicalFormulaOmitted = true;
            }
            List<String> mainRequirements = stripPhysicalRequirements(guard, requirements);
            String mainUnit = guard.containsPhysicalReference(unit) ? "" : unit;
            return new RenderedBlock(mainBlock(definition, mainName, mainDescription, mainFormula,
                    formulaRestricted, physicalFormulaOmitted, mainUnit, mainRequirements, dependencies, guard,
                    restricted), restricted);
        }
        return switch (agent) {
            case MetricKnowledgeRuntime.AGENT_ANALYSIS ->
                    new RenderedBlock(analysisBlock(definition, name, description, formula, formulaRestricted, unit,
                            requirements, dependencies, guard, restricted), restricted);
            case MetricKnowledgeRuntime.AGENT_SQL ->
                    new RenderedBlock(sqlBlock(definition, name, description, formula, formulaRestricted, unit,
                            requirements, dependencies, guard, restricted), restricted);
            default -> throw new IllegalStateException("未知指标视图");
        };
    }

    private static String mainBlock(MetricDefinition d, String name, String description, String formula,
                                    boolean formulaRestricted, boolean physicalFormulaOmitted, String unit,
                                    List<String> requirements, List<MetricDependency> dependencies,
                                    MetricContentGuard guard, boolean restricted) {
        StringBuilder line = new StringBuilder("- ");
        appendPrefix(line, d, name);
        if (!description.isBlank()) {
            line.append("：").append(description);
        }
        if (!unit.isBlank()) {
            line.append(" 单位：").append(unit).append("。");
        }
        if (!formula.isBlank()) {
            line.append(" 公式：").append(formula).append("。");
        } else if (physicalFormulaOmitted) {
            line.append(" 物理取数公式不在主视图展开，具体计算由分析或 SQL 按授权口径处理。");
        } else if (formulaRestricted) {
            line.append(" 当前权限不支持展开该指标计算公式，只能说明业务定义，无法据此查询具体金额。");
        }
        if (!requirements.isEmpty()) {
            line.append(" 要求：").append(String.join("；", requirements)).append("。");
        }
        List<String> dependencyNames = new ArrayList<>();
        for (MetricDependency dependency : dependencies) {
            if (dependency == null || !guard.canUseDependency(dependency)) {
                continue;
            }
            MetricContentGuard.CheckedText checked = guard.checkText(dependency.name(), dependency.tables());
            if (checked.safe()) {
                String label = clean(checked.text());
                if (!label.isEmpty() && !guard.containsPhysicalReference(label)
                        && !dependencyNames.contains(label)) {
                    dependencyNames.add(label);
                }
            }
        }
        if (!dependencyNames.isEmpty()) {
            line.append(" 业务依赖：").append(String.join("、", dependencyNames)).append("。");
        }
        if (restricted) {
            line.append(guard.tableOnly()
                    ? " 说明：部分取数依赖因当前权限不可用，应根据可用输入判断是否能计算，不得使用无权数据。"
                    : " 说明：部分取数依赖、说明或要求因当前权限/口径无法核实，不能据此完成具体计算。");
        }
        return line.toString();
    }

    private static String analysisBlock(MetricDefinition d, String name, String description, String formula,
                                        boolean formulaRestricted, String unit, List<String> requirements,
                                        List<MetricDependency> dependencies, MetricContentGuard guard,
                                        boolean restricted) {
        StringBuilder line = new StringBuilder("- ");
        appendPrefix(line, d, name);
        if (!description.isBlank()) {
            line.append("：").append(description);
        }
        if (!unit.isBlank()) {
            line.append(" 单位：").append(unit).append("。");
        }
        if (!formula.isBlank()) {
            line.append(" 公式：").append(formula).append("。");
        } else if (formulaRestricted) {
            line.append(" 当前权限不支持展开该指标计算公式，只能说明业务定义，无法据此查询具体金额。");
        }
        if (!requirements.isEmpty()) {
            line.append(" 要求：").append(String.join("；", requirements)).append("。");
        }
        int number = 1;
        boolean dependencyOmitted = false;
        for (MetricDependency dependency : dependencies) {
            if (dependency == null) {
                continue;
            }
            if (!guard.canUseDependency(dependency)) {
                dependencyOmitted = true;
                continue;
            }
            MetricContentGuard.CheckedText nameCheck = guard.checkText(dependency.name(), dependency.tables());
            String depName = nameCheck.safe() ? clean(nameCheck.text()) : "依赖" + number;
            line.append("\n  ").append(number++).append(") ").append(depName);
            if (!dependency.tables().isEmpty()) {
                line.append("（表：").append(String.join("、", dependency.tables())).append("）");
            }
            line.append("：").append(clean(dependency.acquisition()));
        }
        if (dependencyOmitted || (restricted && formula.isBlank())) {
            line.append(guard.tableOnly()
                    ? "\n  说明：部分取数路径因当前权限不可用；应根据可用输入判断能否计算，不得使用无权数据或编造缺失条件。"
                    : "\n  说明：部分依赖或取数说明因当前权限/口径无法核实，不能据此计算，也不能把缺失条件当作完整口径。");
        }
        return line.toString();
    }

    private static String sqlBlock(MetricDefinition d, String name, String description, String formula,
                                   boolean formulaRestricted, String unit, List<String> requirements,
                                   List<MetricDependency> dependencies, MetricContentGuard guard, boolean restricted) {
        StringBuilder line = new StringBuilder("- ");
        appendPrefix(line, d, name);
        if (!formula.isBlank()) {
            line.append("：公式：").append(formula).append("。");
        } else if (formulaRestricted) {
            line.append("：当前权限不支持展开该指标计算公式，不得猜测列或条件生成完整结果。");
        }
        if (!unit.isBlank()) {
            line.append(" 单位：").append(unit).append("。");
        }
        if (!requirements.isEmpty()) {
            line.append(" 要求：").append(String.join("；", requirements)).append("。");
        }
        List<MetricDependency> allowed = new ArrayList<>();
        boolean dependencyOmitted = false;
        for (MetricDependency dependency : dependencies) {
            if (dependency == null) {
                continue;
            }
            if (guard.canUseDependency(dependency)) {
                allowed.add(dependency);
            } else {
                dependencyOmitted = true;
            }
        }
        if (!allowed.isEmpty()) {
            line.append(" 依赖：");
            int number = 1;
            for (MetricDependency dependency : allowed) {
                if (number > 1) {
                    line.append("；");
                }
                MetricContentGuard.CheckedText nameCheck = guard.checkText(dependency.name(), dependency.tables());
                String depName = nameCheck.safe() ? clean(nameCheck.text()) : "依赖" + number;
                line.append(number++).append(") ").append(depName);
                if (!dependency.tables().isEmpty()) {
                    line.append("（表：").append(String.join("、", dependency.tables())).append("）");
                }
                line.append("：").append(clean(dependency.acquisition()));
            }
            line.append("。");
        }
        if (dependencyOmitted || (restricted && formula.isBlank())) {
            line.append(" 说明：部分依赖或计算要求因当前权限/口径无法核实，不得猜测列、条件或缺条件生成看似完整的结果。");
        }
        return line.toString();
    }

    private static String safeText(MetricContentGuard guard, String text, List<String> declaredTables) {
        MetricContentGuard.CheckedText checked = guard.checkText(text, declaredTables);
        return checked.safe() ? clean(checked.text()) : "";
    }

    /** MAIN 视图去掉含物理标识的完整语义单元，不拼凑残缺公式。 */
    private static String stripPhysicalSegments(MetricContentGuard guard, String text) {
        if (text == null || text.isBlank()) {
            return "";
        }
        StringBuilder safe = new StringBuilder();
        for (String segment : text.split("(?<=[。；;])")) {
            if (!segment.isBlank() && !guard.containsPhysicalReference(segment)) {
                safe.append(segment);
            }
        }
        return clean(safe.toString());
    }

    private static List<String> stripPhysicalRequirements(MetricContentGuard guard, List<String> requirements) {
        List<String> safe = new ArrayList<>();
        for (String requirement : requirements) {
            if (requirement == null || requirement.isBlank()) {
                continue;
            }
            StringBuilder kept = new StringBuilder();
            for (String segment : requirement.split("(?<=[；;])")) {
                if (!segment.isBlank() && !guard.containsPhysicalReference(segment)) {
                    kept.append(segment);
                }
            }
            String value = clean(kept.toString());
            if (!value.isEmpty()) {
                safe.add(value);
            }
        }
        return safe;
    }

    private static List<String> declaredTables(MetricDefinition definition) {
        Set<String> tables = new LinkedHashSet<>();
        if (definition.dependencies() != null) {
            for (MetricDependency dependency : definition.dependencies()) {
                if (dependency != null && dependency.tables() != null) {
                    for (String table : dependency.tables()) {
                        if (table != null && !table.isBlank()) {
                            tables.add(table.trim().toLowerCase(Locale.ROOT));
                        }
                    }
                }
            }
        }
        return List.copyOf(tables);
    }

    private static void appendPrefix(StringBuilder line, MetricDefinition d, String safeName) {
        line.append("[指标 ").append(d.id()).append("｜v").append(d.version()).append("] ").append(safeName);
    }

    private static void appendConflictNotices(String agent, Map<Long, MetricDefinition> definitions,
                                              MetricContentGuard guard, List<String> notices) {
        Map<String, List<MetricDefinition>> byName = new LinkedHashMap<>();
        for (MetricDefinition definition : definitions.values()) {
            String name = guard.safeLabel(definition.name(), declaredTables(definition), "指标" + definition.id());
            if (MetricKnowledgeRuntime.AGENT_MAIN.equals(agent) && guard.containsPhysicalReference(name)) {
                name = "指标" + definition.id();
            }
            String key = clean(name);
            if (!key.isEmpty()) {
                byName.computeIfAbsent(key, ignored -> new ArrayList<>()).add(definition);
            }
        }
        for (Map.Entry<String, List<MetricDefinition>> entry : byName.entrySet()) {
            List<MetricDefinition> list = entry.getValue();
            if (list.size() < 2) {
                continue;
            }
            Set<String> formulas = new LinkedHashSet<>();
            for (MetricDefinition definition : list) {
                formulas.add(clean(definition.formula()) + "|" + clean(definition.unit()));
            }
            if (formulas.size() > 1) {
                String ids = list.stream().map(item -> String.valueOf(item.id()))
                        .reduce((left, right) -> left + "、" + right).orElse("");
                notices.add("指标名称「" + entry.getKey() + "」存在多个不同口径定义（ID：" + ids
                        + "），必须先向用户澄清采用哪一口径，不得自行选择或混用");
            }
        }
    }

    private static String header(String agentType) {
        return switch (normalizeAgent(agentType)) {
            case MetricKnowledgeRuntime.AGENT_ANALYSIS ->
                    MARKER + "\n以下为企业标准指标口径，分析计算与结论必须遵循；业务定义、公式、单位、依赖和要求均来自权威目录，不得自行改写。";
            case MetricKnowledgeRuntime.AGENT_SQL ->
                    MARKER + "\n以下为本次取数涉及的指标口径与依赖获取说明；只查询当前授权 Schema 中的表字段，不得使用未授权表。";
            default ->
                    MARKER + "\n以下为当前会话已确认的企业指标口径；回答、规划和计算必须遵循，不得自行编造或改写公式。";
        };
    }

    private static String normalizeAgent(String agentType) {
        if (agentType == null) {
            return MetricKnowledgeRuntime.AGENT_MAIN;
        }
        return switch (agentType.trim().toUpperCase(Locale.ROOT)) {
            case MetricKnowledgeRuntime.AGENT_ANALYSIS -> MetricKnowledgeRuntime.AGENT_ANALYSIS;
            case MetricKnowledgeRuntime.AGENT_SQL -> MetricKnowledgeRuntime.AGENT_SQL;
            default -> MetricKnowledgeRuntime.AGENT_MAIN;
        };
    }

    private static String clean(String value) {
        if (value == null) {
            return "";
        }
        return value.replaceAll("\\s+", " ").strip();
    }

    private static List<KnowledgeOmissionHint> cleanHints(List<KnowledgeOmissionHint> source) {
        if (source == null || source.isEmpty()) {
            return List.of();
        }
        List<KnowledgeOmissionHint> result = new ArrayList<>();
        for (KnowledgeOmissionHint hint : source) {
            if (hint != null && hint.id() > 0) {
                result.add(hint);
            }
        }
        return List.copyOf(result);
    }

    private static int safeAdd(int budget, int overflow) {
        long sum = (long) budget + overflow;
        return sum > Integer.MAX_VALUE ? Integer.MAX_VALUE : (int) sum;
    }

    private record Block(long id, String text) {
    }

    private record RenderedBlock(String text, boolean restricted) {
    }
}
