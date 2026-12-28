package com.qiheng.erp.ai.capability.knowledge.domain;

import java.util.List;
import java.util.Map;

/** 一轮领域知识检索、合并、升级的结构化轨迹，写入 DOMAIN_RETRIEVAL 流水。 */
public record DomainTurnTrace(String trigger, DomainQueryDecision decision, DomainRetrievalTrace retrieval,
                              List<Long> addedIds, List<Long> upgradedIds, List<Long> rehitIds,
                              Map<Long, Double> coverageByParent, List<Long> invalidCandidateIds,
                              int historyTurns, int knownTopicCount, List<String> warnings,
                              long totalMillis) {

    public DomainTurnTrace {
        addedIds = addedIds == null ? List.of() : List.copyOf(addedIds);
        upgradedIds = upgradedIds == null ? List.of() : List.copyOf(upgradedIds);
        rehitIds = rehitIds == null ? List.of() : List.copyOf(rehitIds);
        coverageByParent = coverageByParent == null ? Map.of() : Map.copyOf(coverageByParent);
        invalidCandidateIds = invalidCandidateIds == null ? List.of() : List.copyOf(invalidCandidateIds);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }
}
