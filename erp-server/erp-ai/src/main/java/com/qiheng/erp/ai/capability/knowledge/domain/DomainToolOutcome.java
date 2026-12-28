package com.qiheng.erp.ai.capability.knowledge.domain;

import java.util.List;
import java.util.Map;

/** 领域知识工具搜索的结构化结果；不可用时 updatedMap 为 null，避免写回未核实状态。 */
public record DomainToolOutcome(Map<Long, DomainKnowledgeBlock> updatedMap,
                                List<DomainKnowledgeBlock> resultBlocks, DomainTurnTrace trace,
                                List<String> warnings, String message, String error,
                                boolean serviceUnavailable, Map<Long, Long> upgradedChildToParent) {

    public DomainToolOutcome {
        resultBlocks = resultBlocks == null ? List.of() : List.copyOf(resultBlocks);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
        upgradedChildToParent = upgradedChildToParent == null ? Map.of() : Map.copyOf(upgradedChildToParent);
    }

    public DomainToolOutcome(Map<Long, DomainKnowledgeBlock> updatedMap, List<DomainKnowledgeBlock> resultBlocks,
                             DomainTurnTrace trace, List<String> warnings, String message, String error,
                             boolean serviceUnavailable) {
        this(updatedMap, resultBlocks, trace, warnings, message, error, serviceUnavailable, Map.of());
    }

    public static DomainToolOutcome unavailable(DomainTurnTrace trace, String error) {
        return new DomainToolOutcome(null, List.of(), trace, List.of(), null, error, true, Map.of());
    }
}
