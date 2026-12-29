package com.qiheng.erp.ai.capability.knowledge.metric;

import java.util.List;

/**
 * 单轮指标检索轨迹：保留来源、排名、原始分数、重排分数和耗时，供评测与排障。
 */
public record MetricRetrievalTrace(
        String question,
        MetricExtraction extraction,
        boolean extractionSucceeded,
        long extractionMillis,
        List<RouteTrace> routes,
        List<CandidateTrace> candidates,
        List<ScoredTrace> scores,
        double threshold,
        boolean rerankCalled,
        boolean rerankSucceeded,
        String rerankError,
        long rerankMillis,
        long esMillis,
        long totalMillis,
        List<Long> selectedIds,
        List<String> warnings) {

    public MetricRetrievalTrace {
        extraction = extraction == null ? MetricExtraction.EMPTY : extraction;
        routes = routes == null ? List.of() : List.copyOf(routes);
        candidates = candidates == null ? List.of() : List.copyOf(candidates);
        scores = scores == null ? List.of() : List.copyOf(scores);
        selectedIds = selectedIds == null ? List.of() : List.copyOf(selectedIds);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    /** 单路 ES 召回轨迹。 */
    public record RouteTrace(String source, boolean failed, String error, long tookMillis, List<HitTrace> hits) {
        public RouteTrace {
            hits = hits == null ? List.of() : List.copyOf(hits);
        }
    }

    /** 单条命中轨迹。 */
    public record HitTrace(Long id, int rank, Double score, Integer version) {
    }

    /** 合并后的候选来源轨迹。 */
    public record CandidateTrace(Long id, String name, Integer version, List<Provenance> provenances) {
        public CandidateTrace {
            provenances = provenances == null ? List.of() : List.copyOf(provenances);
        }
    }

    /** 某一路的精确来源与排名。 */
    public record Provenance(String source, int rank, Double score) {
    }

    /** 重排评分轨迹。 */
    public record ScoredTrace(Long id, double score, boolean passed, Double retrievalScore, Double finalScore) {
        public ScoredTrace(Long id, double score, boolean passed) {
            this(id, score, passed, null, score);
        }
    }
}
