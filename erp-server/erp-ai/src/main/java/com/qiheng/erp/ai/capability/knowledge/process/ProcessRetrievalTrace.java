package com.qiheng.erp.ai.capability.knowledge.process;

import java.util.List;

/**
 * 流程知识多路检索轨迹：记录五路召回候选、RRF 融合、相关性过滤与已有知识去重，供流水与评测追溯。
 */
public record ProcessRetrievalTrace(String trigger, String rawQuery, String rewrittenQuery, boolean needRetrieval,
                                    boolean degraded, String error, int historyTurns, List<String> processNames,
                                    List<String> operationNames, List<RouteTrace> routes,
                                    List<CandidateTrace> candidates, List<Long> rehitIds, List<Long> passedIds,
                                    List<String> warnings, long retrievalMillis, long totalMillis,
                                    boolean unavailable) {

    public ProcessRetrievalTrace {
        processNames = processNames == null ? List.of() : List.copyOf(processNames);
        operationNames = operationNames == null ? List.of() : List.copyOf(operationNames);
        routes = routes == null ? List.of() : List.copyOf(routes);
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
        rehitIds = rehitIds == null ? List.of() : List.copyOf(rehitIds);
        passedIds = passedIds == null ? List.of() : List.copyOf(passedIds);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    public record RouteTrace(String source, boolean failed, String error, long tookMillis, List<HitTrace> hits) {
        public RouteTrace {
            hits = hits == null ? List.of() : List.copyOf(hits);
        }
    }

    public record HitTrace(long id, int rank, Double score, Integer version) {
    }

    public record Provenance(String source, int rank, Double score) {
    }

    public record CandidateTrace(long id, String knowledgeType, String name, Integer version,
                                 List<Provenance> provenances, double retrievalScore, boolean passed,
                                 boolean exactHit, Double maxVectorScore, Double bestBm25Score,
                                 String rejectedReason, Double modelScore, Double finalScore) {
        public CandidateTrace {
            provenances = provenances == null ? List.of() : List.copyOf(provenances);
        }
    }
}
