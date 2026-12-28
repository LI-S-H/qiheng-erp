package com.qiheng.erp.ai.capability.knowledge.domain;

import java.util.List;

/** 单次领域检索结果：结构化通过候选、重命中 ID 和完整轨迹。 */
public record DomainRetrievalResult(List<DomainRetrievedCandidate> passedCandidates, List<Long> rehitIds,
                                    List<Long> passedIds, DomainRetrievalTrace trace, boolean unavailable,
                                    boolean noHits, boolean rerankAllFailed, List<String> warnings) {

    public DomainRetrievalResult {
        passedCandidates = passedCandidates == null ? List.of() : List.copyOf(passedCandidates);
        rehitIds = rehitIds == null ? List.of() : List.copyOf(rehitIds);
        passedIds = passedIds == null ? List.of() : List.copyOf(passedIds);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    public static DomainRetrievalResult empty(DomainRetrievalTrace trace) {
        return new DomainRetrievalResult(List.of(), List.of(), List.of(), trace, false, false, false,
                trace == null ? List.of() : trace.warnings());
    }
}
