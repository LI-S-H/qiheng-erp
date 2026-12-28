package com.qiheng.erp.ai.capability.knowledge.domain;

import java.util.List;

/** 检索通过综合门槛的新候选，ID 后续由 DomainKnowledgeService 批量回查 MySQL 核实。 */
public record DomainRetrievedCandidate(long id, long documentId, Long parentId, String content,
                                       String contentHash, String domain, String embeddingModel,
                                       double retrievalScore, double modelScore, double finalScore,
                                       List<DomainRetrievalTrace.Provenance> provenances) {

    public DomainRetrievedCandidate {
        provenances = provenances == null ? List.of() : List.copyOf(provenances);
    }
}
