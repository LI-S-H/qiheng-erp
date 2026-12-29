package com.qiheng.erp.ai.capability.knowledge.process;

import java.util.List;

/** 流程知识 ES 候选：回查 MySQL 后以权威文档为准。 */
public record ProcessRetrievedCandidate(long id, String knowledgeType, String name, List<String> aliases,
                                        String description, int version, double retrievalScore,
                                        List<ProcessRetrievalTrace.Provenance> provenances, boolean exactHit,
                                        Double maxVectorScore, Double bestBm25Score) {

    public ProcessRetrievedCandidate {
        aliases = aliases == null ? List.of() : List.copyOf(aliases);
        provenances = provenances == null ? List.of() : List.copyOf(provenances);
    }
}
