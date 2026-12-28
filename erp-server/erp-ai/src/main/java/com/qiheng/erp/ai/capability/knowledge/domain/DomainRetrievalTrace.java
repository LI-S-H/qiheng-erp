package com.qiheng.erp.ai.capability.knowledge.domain;

import java.util.List;

/** 领域检索结构化轨迹，用于 ai_agent_trace DOMAIN_RETRIEVAL 与测试报告。 */
public record DomainRetrievalTrace(String trigger, String question, String rewrittenQuery,
                                   boolean needRetrieval, boolean decisionDegraded, String decisionError,
                                   int historyTurns, int knownTopicCount,
                                   List<RouteTrace> routes, List<CandidateTrace> candidates,
                                   List<ScoredTrace> scores, double threshold,
                                   List<Long> rehitIds, List<Long> passedIds,
                                   List<DomainRerankResult.BatchTrace> rerankBatches, String rerankModel,
                                   boolean allRoutesFailed, boolean rerankAllFailed, boolean partialFailure,
                                   List<String> warnings, long retrievalMillis, long rerankMillis,
                                   long totalMillis) {

    public DomainRetrievalTrace {
        routes = routes == null ? List.of() : List.copyOf(routes);
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
        scores = scores == null ? List.of() : List.copyOf(scores);
        rehitIds = rehitIds == null ? List.of() : List.copyOf(rehitIds);
        passedIds = passedIds == null ? List.of() : List.copyOf(passedIds);
        rerankBatches = rerankBatches == null ? List.of() : List.copyOf(rerankBatches);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    /** 单路 ES 召回轨迹。 */
    public record RouteTrace(String source, boolean failed, String error, long tookMillis, List<HitTrace> hits) {
        public RouteTrace {
            hits = hits == null ? List.of() : List.copyOf(hits);
        }
    }

    /** 单路命中项。 */
    public record HitTrace(Long id, int rank, Double score, Long documentId, Long parentId, String contentHash) {
    }

    /** 合并后的候选及其各路来源。 */
    public record CandidateTrace(Long id, Long documentId, Long parentId, String contentHash,
                                 List<Provenance> provenances, Double retrievalScore) {
        public CandidateTrace {
            provenances = provenances == null ? List.of() : List.copyOf(provenances);
        }
    }

    /** 某一路的命中来源。 */
    public record Provenance(String source, int rank, Double score) {
    }

    /** 综合评分项；缺少模型分时 modelScore/finalScore 为 null，passed=false。 */
    public record ScoredTrace(Long id, Double retrievalScore, Double modelScore, Double finalScore,
                              boolean passed, String reason) {
    }
}
