package com.qiheng.erp.ai.capability.knowledge.domain;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 新用户轮或恢复复核后的领域知识结果；渲染运行时与预算准入由智能体接入层负责。
 */
public record DomainTurnResult(
        Map<Long, DomainKnowledgeBlock> existingContext,
        Map<Long, DomainKnowledgeBlock> domainContext,
        Set<Long> addedIds,
        Set<Long> upgradedIds,
        Set<Long> rehitIds,
        Map<Long, Double> coverageByParent,
        List<Long> invalidCandidateIds,
        Map<Long, Long> upgradedChildToParent,
        List<String> notices,
        boolean stateReplace,
        int maxTokens,
        int overflowTokens,
        DomainTurnTrace trace) {

    public DomainTurnResult {
        existingContext = copyBlocks(existingContext);
        domainContext = copyBlocks(domainContext);
        addedIds = addedIds == null ? Set.of() : Set.copyOf(new LinkedHashSet<>(addedIds));
        upgradedIds = upgradedIds == null ? Set.of() : Set.copyOf(new LinkedHashSet<>(upgradedIds));
        rehitIds = rehitIds == null ? Set.of() : Set.copyOf(new LinkedHashSet<>(rehitIds));
        coverageByParent = coverageByParent == null ? Map.of() : Map.copyOf(coverageByParent);
        invalidCandidateIds = invalidCandidateIds == null ? List.of() : List.copyOf(invalidCandidateIds);
        upgradedChildToParent = upgradedChildToParent == null ? Map.of() : Map.copyOf(upgradedChildToParent);
        notices = notices == null ? List.of() : List.copyOf(notices);
        maxTokens = Math.max(1, maxTokens);
        overflowTokens = Math.max(0, overflowTokens);
    }

    private static Map<Long, DomainKnowledgeBlock> copyBlocks(Map<Long, DomainKnowledgeBlock> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<Long, DomainKnowledgeBlock> copy = new LinkedHashMap<>();
        for (Map.Entry<Long, DomainKnowledgeBlock> entry : source.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                copy.put(entry.getKey(), entry.getValue());
            }
        }
        return Collections.unmodifiableMap(copy);
    }
}
