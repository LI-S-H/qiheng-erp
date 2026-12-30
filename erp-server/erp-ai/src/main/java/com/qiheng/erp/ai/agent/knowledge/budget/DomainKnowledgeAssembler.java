package com.qiheng.erp.ai.agent.knowledge.budget;

import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.context.KnowledgeOmissionState;
import com.qiheng.erp.ai.agent.knowledge.renderer.DomainKnowledgeRenderer;
import com.qiheng.erp.ai.capability.knowledge.common.model.KnowledgeOmissionHint;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeBlock;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainTurnResult;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.OptionalInt;
import java.util.Set;

/**
 * 领域知识预算准入：保留父块升级策略，但只有通过预渲染预算的整块/完整父块才进入权威 Map；
 * 升级失败时保留已有子块，被省略的候选仅按版本懒更新补读提示。
 */
public final class DomainKnowledgeAssembler {

    private static final int UNBOUNDED = 1_000_000;

    public KnowledgeAdmissionOutcome<DomainKnowledgeRuntime> assemble(DomainTurnResult result,
                                                                      KnowledgeOmissionState currentState) {
        KnowledgeOmissionState state = currentState == null ? KnowledgeOmissionState.empty() : currentState;
        if (result == null) {
            return new KnowledgeAdmissionOutcome<>(null, state);
        }
        if (!result.stateReplace()) {
            return new KnowledgeAdmissionOutcome<>(DomainKnowledgeRuntime.from(result), state);
        }
        KnowledgeBudgetPolicy policy = KnowledgeBudgetPolicy.domain(result.maxTokens(), result.overflowTokens());
        Map<Long, DomainKnowledgeBlock> existing = new LinkedHashMap<>(result.existingContext());
        Map<Long, DomainKnowledgeBlock> merged = new LinkedHashMap<>(result.domainContext());
        Map<Long, List<Long>> childrenByParent = childrenByParent(result.upgradedChildToParent());
        List<Long> candidateIds = candidateOrder(result, existing, merged);
        Map<Long, DomainKnowledgeBlock> accepted = new LinkedHashMap<>();
        boolean stop = false;
        List<Long> omitted = new ArrayList<>();
        for (Long id : candidateIds) {
            DomainKnowledgeBlock block = merged.get(id);
            if (block == null) {
                continue;
            }
            if (stop) {
                omitted.add(id);
                continue;
            }
            Map<Long, DomainKnowledgeBlock> trialAccepted = new LinkedHashMap<>(accepted);
            trialAccepted.put(id, block);
            List<DomainKnowledgeBlock> trialBlocks = orderedBlocks(existing, merged, trialAccepted, childrenByParent);
            int tokens = tokens(result, trialBlocks, List.of());
            if (tokens <= policy.normalTokens()) {
                accepted.put(id, block);
                continue;
            }
            if (tokens <= policy.hardLimit()) {
                accepted.put(id, block);
                stop = true;
                continue;
            }
            omitted.add(id);
        }
        // 以实际 Renderer 渲染结果为准：权威 Map 只保留真正展示正文的块，新候选、父块升级结果
        // 以及 MySQL 刷新后的已有块都重新核算预算；父块放不下时自动回退到仍存在的原子块。
        Map<Long, DomainKnowledgeBlock> finalMap;
        List<KnowledgeOmissionHint> candidateHints;
        DomainKnowledgeRuntime probeRuntime;
        while (true) {
            finalMap = new LinkedHashMap<>();
            for (DomainKnowledgeBlock block : orderedBlocks(existing, merged, accepted, childrenByParent)) {
                finalMap.put(block.id(), block);
            }
            candidateHints = new ArrayList<>();
            for (KnowledgeOmissionHint hint : hintsFor(omitted, merged, state)) {
                if (merged.containsKey(hint.id())) {
                    candidateHints.add(hint);
                }
            }
            probeRuntime = new DomainKnowledgeRuntime(DomainKnowledgeRuntime.AGENT_MAIN, finalMap,
                    result.maxTokens(), result.overflowTokens(), result.notices(), true, Set.of(), Set.of(),
                    Set.of()).withPromptOmitted(candidateHints);
            Set<Long> included = new LinkedHashSet<>(probeRuntime.rendered().includedIds());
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
        Set<Long> acceptedIds = new LinkedHashSet<>();
        Set<Long> acceptedUpgrades = new LinkedHashSet<>();
        Map<Long, Long> acceptedChildToParent = new LinkedHashMap<>();
        for (Long id : accepted.keySet()) {
            if (result.upgradedIds().contains(id)) {
                acceptedUpgrades.add(id);
                for (Long child : childrenByParent.getOrDefault(id, List.of())) {
                    acceptedChildToParent.put(child, id);
                }
            } else {
                acceptedIds.add(id);
            }
        }
        KnowledgeOmissionState updated = state;
        for (Long id : finalMap.keySet()) {
            updated = updated.without(KnowledgeOmissionState.DOMAIN, id);
        }
        for (Long invalid : result.invalidCandidateIds()) {
            updated = updated.without(KnowledgeOmissionState.DOMAIN, invalid);
        }
        Set<Long> listedHintIds = new LinkedHashSet<>(probeRuntime.rendered().listedHintIds());
        List<KnowledgeOmissionHint> shownHints = new ArrayList<>();
        for (KnowledgeOmissionHint hint : candidateHints) {
            if (listedHintIds.contains(hint.id())) {
                shownHints.add(hint);
                updated = updated.withPrompted(KnowledgeOmissionState.DOMAIN, hint.id(), hint.version());
            }
        }
        DomainKnowledgeRuntime runtime = new DomainKnowledgeRuntime(DomainKnowledgeRuntime.AGENT_MAIN, finalMap,
                result.maxTokens(), result.overflowTokens(), result.notices(), true, acceptedIds, acceptedUpgrades,
                result.rehitIds()).withPromptOmitted(shownHints);
        runtime.recordUpgradeMapping(acceptedChildToParent);
        List<DomainKnowledgeBlock> promptBlocks = new ArrayList<>();
        for (KnowledgeOmissionHint hint : shownHints) {
            DomainKnowledgeBlock block = merged.get(hint.id());
            if (block != null) {
                promptBlocks.add(block);
            }
        }
        runtime.rememberToolResults(promptBlocks);
        return new KnowledgeAdmissionOutcome<>(runtime, updated);
    }

    /** 恢复复核时同样对刷新后的完整块/父块重新核算预算，避免失效版本或超限正文驻留权威 Map。 */
    public KnowledgeAdmissionOutcome<DomainKnowledgeRuntime> revalidate(DomainTurnResult result,
                                                                        KnowledgeOmissionState currentState) {
        KnowledgeOmissionState state = currentState == null ? KnowledgeOmissionState.empty() : currentState;
        if (result == null) {
            return new KnowledgeAdmissionOutcome<>(null, state);
        }
        if (!result.stateReplace()) {
            return new KnowledgeAdmissionOutcome<>(DomainKnowledgeRuntime.from(result), state);
        }
        return assemble(result, state);
    }

    private List<Long> candidateOrder(DomainTurnResult result, Map<Long, DomainKnowledgeBlock> existing,
                                      Map<Long, DomainKnowledgeBlock> merged) {
        List<Long> order = new ArrayList<>();
        for (Long id : merged.keySet()) {
            if ((result.addedIds().contains(id) || result.upgradedIds().contains(id)) && !order.contains(id)) {
                order.add(id);
            }
        }
        if (order.isEmpty() && result.addedIds().isEmpty() && result.upgradedIds().isEmpty()) {
            for (Long id : merged.keySet()) {
                if (!existing.containsKey(id)) {
                    order.add(id);
                }
            }
        }
        return order;
    }

    private Map<Long, List<Long>> childrenByParent(Map<Long, Long> childToParent) {
        Map<Long, List<Long>> result = new LinkedHashMap<>();
        if (childToParent != null) {
            childToParent.forEach((child, parent) -> {
                if (parent != null && child != null) {
                    result.computeIfAbsent(parent, ignored -> new ArrayList<>()).add(child);
                }
            });
        }
        return result;
    }

    private List<DomainKnowledgeBlock> orderedBlocks(Map<Long, DomainKnowledgeBlock> existing,
                                                     Map<Long, DomainKnowledgeBlock> merged,
                                                     Map<Long, DomainKnowledgeBlock> accepted,
                                                     Map<Long, List<Long>> childrenByParent) {
        Set<Long> removed = new LinkedHashSet<>();
        for (Long id : accepted.keySet()) {
            removed.addAll(childrenByParent.getOrDefault(id, List.of()));
        }
        Set<Long> seen = new LinkedHashSet<>();
        List<DomainKnowledgeBlock> ordered = new ArrayList<>();
        for (Map.Entry<Long, DomainKnowledgeBlock> entry : accepted.entrySet()) {
            if (entry.getValue() != null && seen.add(entry.getKey())) {
                ordered.add(entry.getValue());
            }
        }
        for (Map.Entry<Long, DomainKnowledgeBlock> entry : existing.entrySet()) {
            if (removed.contains(entry.getKey()) || accepted.containsKey(entry.getKey())) {
                continue;
            }
            DomainKnowledgeBlock block = entry.getValue();
            if (block != null && seen.add(block.id())) {
                ordered.add(block);
            }
        }
        return ordered;
    }

    private List<KnowledgeOmissionHint> hintsFor(List<Long> omitted, Map<Long, DomainKnowledgeBlock> merged,
                                                 KnowledgeOmissionState state) {
        List<KnowledgeOmissionHint> hints = new ArrayList<>();
        for (Long id : omitted) {
            DomainKnowledgeBlock block = merged.get(id);
            if (block == null) {
                continue;
            }
            int version = block.documentVersion();
            if (version > 0 && state.alreadyPrompted(KnowledgeOmissionState.DOMAIN, block.id(), version)
                    && state.version(KnowledgeOmissionState.DOMAIN, block.id()).orElse(version) == version) {
                continue;
            }
            // 同版本已有省略记录时静默跳过；新版本或更早版本记录则重新提示。
            if (state.alreadyPrompted(KnowledgeOmissionState.DOMAIN, block.id(), version)) {
                continue;
            }
            OptionalInt previous = state.version(KnowledgeOmissionState.DOMAIN, block.id());
            boolean updated = previous.isPresent() && previous.getAsInt() != version;
            hints.add(new KnowledgeOmissionHint(block.id(), block.title(), version, updated));
        }
        return hints;
    }

    private int tokens(DomainTurnResult result, List<DomainKnowledgeBlock> blocks,
                       List<KnowledgeOmissionHint> hints) {
        return DomainKnowledgeRenderer.render(blocks, UNBOUNDED, 0, -1, result.notices(), hints).tokens();
    }
}
