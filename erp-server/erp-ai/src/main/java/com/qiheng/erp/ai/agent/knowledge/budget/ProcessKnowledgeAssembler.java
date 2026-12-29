package com.qiheng.erp.ai.agent.knowledge.budget;

import com.qiheng.erp.ai.agent.knowledge.context.KnowledgeOmissionState;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.renderer.ProcessKnowledgeRenderer;
import com.qiheng.erp.ai.capability.knowledge.common.model.KnowledgeOmissionHint;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessTurnResult;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;

/**
 * 操作流程知识预算准入：新检索到的完整文档先预渲染计算 Token，通过 10000+2000 预算的才写入
 * 权威 processContext；被省略的候选不进入 Map，仅在展示补读提示后懒更新 omittedKnowledgeRefs。
 */
public final class ProcessKnowledgeAssembler {

    private static final int UNBOUNDED = 1_000_000;

    public KnowledgeAdmissionOutcome<ProcessKnowledgeRuntime> assemble(ProcessTurnResult result,
                                                                       KnowledgeOmissionState currentState) {
        KnowledgeOmissionState state = currentState == null ? KnowledgeOmissionState.empty() : currentState;
        if (result == null) {
            return new KnowledgeAdmissionOutcome<>(null, state);
        }
        if (!result.stateReplace()) {
            return new KnowledgeAdmissionOutcome<>(ProcessKnowledgeRuntime.from(result), state);
        }
        KnowledgeBudgetPolicy policy = KnowledgeBudgetPolicy.process(result.maxTokens(),
                result.overflowTokens());
        Map<Long, ProcessKnowledge> existing = new LinkedHashMap<>(result.existingContext());
        Map<Long, ProcessKnowledge> merged = new LinkedHashMap<>(result.processContext());
        List<Long> candidateIds = candidateOrder(result, existing, merged);
        Map<Long, ProcessKnowledge> accepted = new LinkedHashMap<>();
        boolean stop = false;
        List<Long> omitted = new ArrayList<>();
        for (Long id : candidateIds) {
            ProcessKnowledge knowledge = merged.get(id);
            if (knowledge == null) {
                continue;
            }
            if (stop) {
                omitted.add(id);
                continue;
            }
            Map<Long, ProcessKnowledge> trialAccepted = new LinkedHashMap<>(accepted);
            trialAccepted.put(id, knowledge);
            List<ProcessKnowledge> trialItems = ordered(existing, trialAccepted);
            int tokens = tokens(result, trialItems, List.of());
            if (tokens <= policy.normalTokens()) {
                accepted.put(id, knowledge);
                continue;
            }
            if (tokens <= policy.hardLimit()) {
                accepted.put(id, knowledge);
                stop = true;
                continue;
            }
            omitted.add(id);
        }
        List<KnowledgeOmissionHint> hints = hintsFor(omitted, merged, state);
        while (true) {
            List<ProcessKnowledge> items = ordered(existing, accepted);
            int tokens = tokens(result, items, hints);
            if (tokens <= policy.hardLimit()) {
                break;
            }
            boolean hasBody = !accepted.isEmpty() || !existing.isEmpty();
            if (!hints.isEmpty() && hasBody) {
                KnowledgeOmissionHint removedHint = hints.removeLast();
                omitted.remove(Long.valueOf(removedHint.id()));
                continue;
            }
            if (!accepted.isEmpty()) {
                List<Long> ordered = new ArrayList<>(accepted.keySet());
                Long removed = ordered.getLast();
                accepted.remove(removed);
                omitted.add(0, removed);
                hints = hintsFor(omitted, merged, state);
                continue;
            }
            // 已有知识在 MySQL 复核刷新后正文变大也可能超出硬上限，此时同样不得留在权威 Map，
            // 转为省略提示并记录版本，保证 State 中的知识均可渲染或已提示。
            List<Long> existingIds = new ArrayList<>(existing.keySet());
            if (!existingIds.isEmpty()) {
                Long removed = existingIds.getLast();
                existing.remove(removed);
                omitted.add(0, removed);
                hints = hintsFor(omitted, merged, state);
                continue;
            }
            // 没有正文可裁剪时由 Renderer 对提示做紧凑/短提示回退，保留 ID 时仍记录省略版本。
            break;
        }
        List<ProcessKnowledge> finalItems = ordered(existing, accepted);
        Map<Long, ProcessKnowledge> finalMap = new LinkedHashMap<>();
        for (ProcessKnowledge item : finalItems) {
            finalMap.put(item.id(), item);
        }
        KnowledgeOmissionState updated = state;
        for (Long id : accepted.keySet()) {
            updated = updated.without(KnowledgeOmissionState.PROCESS, id);
        }
        for (Long invalid : result.invalidIds()) {
            updated = updated.without(KnowledgeOmissionState.PROCESS, invalid);
        }
        List<KnowledgeOmissionHint> candidateHints = new ArrayList<>();
        for (KnowledgeOmissionHint hint : hints) {
            if (merged.containsKey(hint.id())) {
                candidateHints.add(hint);
            }
        }
        ProcessKnowledgeRuntime runtime = new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN,
                finalMap, result.maxTokens(), result.overflowTokens(), result.notices(), true,
                new LinkedHashSet<>(accepted.keySet()), rehitIds(result), candidateHints);
        // 只有最终渲染文本真正展示出来的补读提示才写入省略记录；回退为无 ID 短提示时不标记已提示。
        String renderedText = runtime.rendered().text();
        List<KnowledgeOmissionHint> shownHints = new ArrayList<>();
        for (KnowledgeOmissionHint hint : candidateHints) {
            if (renderedText.contains("ID " + hint.id()) || renderedText.contains(String.valueOf(hint.id()))) {
                shownHints.add(hint);
                updated = updated.withPrompted(KnowledgeOmissionState.PROCESS, hint.id(), hint.version());
            }
        }
        if (shownHints.size() != candidateHints.size()) {
            runtime.retainPromptOmitted(shownHints::contains);
        }
        return new KnowledgeAdmissionOutcome<>(runtime, updated);
    }

    /**
     * 恢复运行或人工确认继续时复核已有知识：不执行新的检索候选准入，但仍确保刷新后的完整正文
     * 不超过硬上限；超出时移出权威 Map 并形成省略提示，避免未渲染正文驻留 State。
     */
    public KnowledgeAdmissionOutcome<ProcessKnowledgeRuntime> revalidate(ProcessTurnResult result,
                                                                         KnowledgeOmissionState currentState) {
        KnowledgeOmissionState state = currentState == null ? KnowledgeOmissionState.empty() : currentState;
        if (result == null) {
            return new KnowledgeAdmissionOutcome<>(null, state);
        }
        if (!result.stateReplace()) {
            return new KnowledgeAdmissionOutcome<>(ProcessKnowledgeRuntime.from(result), state);
        }
        return assemble(result, state);
    }

    private List<Long> candidateOrder(ProcessTurnResult result, Map<Long, ProcessKnowledge> existing,
                                      Map<Long, ProcessKnowledge> merged) {
        List<Long> order = new ArrayList<>();
        for (Long id : result.addedIds()) {
            if (merged.containsKey(id) && !order.contains(id)) {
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

    private List<ProcessKnowledge> ordered(Map<Long, ProcessKnowledge> existing,
                                           Map<Long, ProcessKnowledge> accepted) {
        Set<Long> seen = new LinkedHashSet<>();
        List<ProcessKnowledge> ordered = new ArrayList<>();
        for (Map.Entry<Long, ProcessKnowledge> entry : existing.entrySet()) {
            if (entry.getValue() != null && seen.add(entry.getKey())) {
                // 同一 ID 的新准入版本优先于 possible 并发旧版本。
                ProcessKnowledge refreshed = accepted.get(entry.getKey());
                ordered.add(refreshed != null ? refreshed : entry.getValue());
            }
        }
        for (Map.Entry<Long, ProcessKnowledge> entry : accepted.entrySet()) {
            if (entry.getValue() != null && seen.add(entry.getKey())) {
                ordered.add(entry.getValue());
            }
        }
        return ordered;
    }

    private List<KnowledgeOmissionHint> hintsFor(List<Long> omitted, Map<Long, ProcessKnowledge> merged,
                                                 KnowledgeOmissionState state) {
        List<KnowledgeOmissionHint> hints = new ArrayList<>();
        for (Long id : omitted) {
            ProcessKnowledge item = merged.get(id);
            if (item == null) {
                continue;
            }
            int version = item.version();
            if (version > 0 && state.alreadyPrompted(KnowledgeOmissionState.PROCESS, item.id(), version)) {
                continue;
            }
            OptionalInt previous = state.version(KnowledgeOmissionState.PROCESS, item.id());
            boolean updated = previous.isPresent() && previous.getAsInt() != version;
            hints.add(new KnowledgeOmissionHint(item.id(), item.name(), version, updated));
        }
        return hints;
    }

    private int tokens(ProcessTurnResult result, List<ProcessKnowledge> items,
                       List<KnowledgeOmissionHint> hints) {
        return ProcessKnowledgeRenderer.render(items, UNBOUNDED, 0, -1, result.notices(), hints).tokens();
    }

    private Set<Long> rehitIds(ProcessTurnResult result) {
        if (result.trace() == null || result.trace().retrieval() == null) {
            return Set.of();
        }
        return new LinkedHashSet<>(result.trace().retrieval().rehitIds());
    }
}
