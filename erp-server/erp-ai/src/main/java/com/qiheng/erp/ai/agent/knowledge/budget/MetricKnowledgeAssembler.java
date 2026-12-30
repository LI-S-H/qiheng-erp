package com.qiheng.erp.ai.agent.knowledge.budget;

import com.qiheng.erp.ai.agent.knowledge.context.KnowledgeOmissionState;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.renderer.MetricKnowledgeRenderer;
import com.qiheng.erp.ai.capability.knowledge.common.model.KnowledgeOmissionHint;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricTurnResult;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;

/**
 * 指标知识预算准入：按新增优先级逐条尝试加入权威 Map，先预渲染核算预算再决定是否落 Map。
 *
 * <p>正常预算内继续尝试下一条；进入最后一条宽限后加入并停止；超过硬上限则跳过该条并继续尝试
 * 更短候选。因预算未进入 Map 的知识只生成本轮补读提示，并按版本懒更新省略记录。</p>
 */
public final class MetricKnowledgeAssembler {

    private static final int UNBOUNDED = 1_000_000;

    public KnowledgeAdmissionOutcome<MetricKnowledgeRuntime> assemble(MetricTurnResult result,
                                                                      KnowledgeOmissionState currentState) {
        KnowledgeOmissionState state = currentState == null ? KnowledgeOmissionState.empty() : currentState;
        if (result == null) {
            return new KnowledgeAdmissionOutcome<>(null, state);
        }
        if (!result.stateReplace()) {
            return new KnowledgeAdmissionOutcome<>(MetricKnowledgeRuntime.from(result), state);
        }
        KnowledgeBudgetPolicy policy = KnowledgeBudgetPolicy.metric(result.maxContextTokens(),
                result.overflowTokens());
        Map<Long, MetricDefinition> existing = new LinkedHashMap<>(result.existingContext());
        Map<Long, MetricDefinition> merged = new LinkedHashMap<>(result.metricContext());
        List<Long> candidates = candidateOrder(result, existing, merged);
        Map<Long, MetricDefinition> accepted = new LinkedHashMap<>();
        boolean stop = false;
        List<Long> omitted = new ArrayList<>();
        for (Long id : candidates) {
            MetricDefinition definition = merged.get(id);
            if (definition == null) {
                continue;
            }
            if (stop) {
                omitted.add(id);
                continue;
            }
            Map<Long, MetricDefinition> trial = buildMap(existing, accepted, id, definition);
            int tokens = tokens(result, trial, acceptedIds(accepted, id), List.of());
            if (tokens <= policy.normalTokens()) {
                accepted.put(id, definition);
                continue;
            }
            if (tokens <= policy.hardLimit()) {
                accepted.put(id, definition);
                stop = true;
                continue;
            }
            omitted.add(id);
        }
        // 以实际 Renderer 渲染结果为准：权威 Map 只保留真正出现在 System 正文中的定义，
        // 新检索候选和 MySQL 刷新后的已有定义都重新核算预算；放不下时不得保留失效旧版。
        MetricKnowledgeRuntime runtime;
        Set<Long> acceptedIds;
        List<KnowledgeOmissionHint> candidateHints;
        while (true) {
            Map<Long, MetricDefinition> finalMap = buildMap(existing, accepted, null, null);
            candidateHints = new ArrayList<>();
            for (KnowledgeOmissionHint hint : hintsFor(omitted, merged, state)) {
                if (merged.containsKey(hint.id())) {
                    candidateHints.add(hint);
                }
            }
            acceptedIds = new LinkedHashSet<>(accepted.keySet());
            runtime = new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_MAIN, finalMap,
                    result.authorizedSchema(), result.maxContextTokens(), result.overflowTokens(), result.notices(),
                    true, acceptedIds, result.tableOnlyAuthorization(), result.catalog(), candidateHints);
            Set<Long> included = new LinkedHashSet<>(runtime.rendered().includedIds());
            List<Long> missing = new ArrayList<>();
            for (Long id : finalMap.keySet()) {
                if (!included.contains(id)) {
                    missing.add(id);
                }
            }
            if (missing.isEmpty()) {
                break;
            }
            Long removed = missing.getLast();
            if (accepted.containsKey(removed)) {
                accepted.remove(removed);
            } else {
                existing.remove(removed);
            }
            if (!omitted.contains(removed)) {
                omitted.add(0, removed);
            }
        }
        Map<Long, MetricDefinition> finalMap = buildMap(existing, accepted, null, null);
        KnowledgeOmissionState updated = state;
        for (Long id : finalMap.keySet()) {
            updated = updated.without(KnowledgeOmissionState.METRIC, id);
        }
        for (Long invalid : result.invalidIds()) {
            updated = updated.without(KnowledgeOmissionState.METRIC, invalid);
        }
        // 只有 Renderer 结构化返回的真实展示提示 ID 才写入省略记录。
        Set<Long> listedHintIds = new LinkedHashSet<>(runtime.rendered().listedHintIds());
        List<KnowledgeOmissionHint> shownHints = new ArrayList<>();
        for (KnowledgeOmissionHint hint : candidateHints) {
            if (listedHintIds.contains(hint.id())) {
                shownHints.add(hint);
                updated = updated.withPrompted(KnowledgeOmissionState.METRIC, hint.id(), hint.version());
            }
        }
        if (shownHints.size() != candidateHints.size()) {
            runtime = runtime.withOmittedHints(shownHints);
        }
        return new KnowledgeAdmissionOutcome<>(runtime, updated);
    }

    /** 重放/复核时同样对刷新后的完整定义重新核算预算，避免超限正文驻留权威 Map。 */
    public KnowledgeAdmissionOutcome<MetricKnowledgeRuntime> revalidate(MetricTurnResult result,
                                                                        KnowledgeOmissionState currentState) {
        KnowledgeOmissionState state = currentState == null ? KnowledgeOmissionState.empty() : currentState;
        if (result == null) {
            return new KnowledgeAdmissionOutcome<>(null, state);
        }
        if (!result.stateReplace()) {
            return new KnowledgeAdmissionOutcome<>(MetricKnowledgeRuntime.from(result), state);
        }
        return assemble(result, state);
    }

    private List<Long> candidateOrder(MetricTurnResult result, Map<Long, MetricDefinition> existing,
                                      Map<Long, MetricDefinition> merged) {
        List<Long> order = new ArrayList<>();
        if (result.trace() != null && result.trace().selectedIds() != null) {
            for (Long id : result.trace().selectedIds()) {
                if (id != null && merged.containsKey(id) && !existing.containsKey(id) && !order.contains(id)) {
                    order.add(id);
                }
            }
        }
        for (Long id : result.addedIds()) {
            if (id != null && merged.containsKey(id) && !existing.containsKey(id) && !order.contains(id)) {
                order.add(id);
            }
        }
        if (order.isEmpty() && result.addedIds().isEmpty()) {
            for (Long id : merged.keySet()) {
                if (!existing.containsKey(id)) {
                    order.add(id);
                }
            }
        }
        return order;
    }

    private Map<Long, MetricDefinition> buildMap(Map<Long, MetricDefinition> existing,
                                                 Map<Long, MetricDefinition> accepted,
                                                 Long extraId, MetricDefinition extra) {
        Map<Long, MetricDefinition> result = new LinkedHashMap<>(existing);
        accepted.forEach(result::put);
        if (extraId != null && extra != null) {
            result.put(extraId, extra);
        }
        return result;
    }

    private Set<Long> acceptedIds(Map<Long, MetricDefinition> accepted, Long extraId) {
        Set<Long> ids = new LinkedHashSet<>(accepted.keySet());
        if (extraId != null) {
            ids.add(extraId);
        }
        return ids;
    }

    private List<KnowledgeOmissionHint> hintsFor(List<Long> omitted, Map<Long, MetricDefinition> merged,
                                                 KnowledgeOmissionState state) {
        List<KnowledgeOmissionHint> hints = new ArrayList<>();
        for (Long id : omitted) {
            MetricDefinition definition = merged.get(id);
            if (definition == null) {
                continue;
            }
            int version = definition.version();
            if (version > 0 && state.alreadyPrompted(KnowledgeOmissionState.METRIC, id, version)) {
                continue;
            }
            OptionalInt previous = state.version(KnowledgeOmissionState.METRIC, id);
            boolean updated = previous.isPresent() && previous.getAsInt() != version;
            hints.add(new KnowledgeOmissionHint(id, definition.name(), version, updated));
        }
        return hints;
    }

    private int tokens(MetricTurnResult result, Map<Long, MetricDefinition> definitions, Set<Long> addedIds,
                       List<KnowledgeOmissionHint> hints) {
        AuthorizedSchemaSnapshot snapshot = result.authorizedSchema();
        Set<String> tables = snapshot == null ? Set.of() : snapshot.tableNames();
        Map<String, Set<String>> columns = new LinkedHashMap<>();
        if (snapshot != null) {
            for (String table : snapshot.tableNames()) {
                columns.put(table, Set.copyOf(snapshot.columnNames(table)));
            }
        }
        Set<String> catalogTables = result.catalog() == null ? null : result.catalog().tableNames();
        Set<String> catalogColumns = result.catalog() == null ? null : result.catalog().allColumnNames();
        return MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, definitions, tables, columns,
                UNBOUNDED, 0, result.notices(), addedIds, result.tableOnlyAuthorization(), catalogTables,
                catalogColumns, hints).tokens();
    }
}
