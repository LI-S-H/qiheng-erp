package com.qiheng.erp.ai.capability.knowledge.domain;

import java.util.List;
import java.util.Map;

/** 领域子块评分结果，保留成功批分数、失败候选和每批诊断。 */
public record DomainRerankResult(Map<Long, Double> scores, List<Long> failedIds, List<String> errors,
                                 List<BatchTrace> batches, boolean allFailed, boolean partialFailure,
                                 String model, long elapsedMillis) {

    public DomainRerankResult {
        scores = scores == null ? Map.of() : Map.copyOf(scores);
        failedIds = failedIds == null ? List.of() : List.copyOf(failedIds);
        errors = errors == null ? List.of() : List.copyOf(errors);
        batches = batches == null ? List.of() : List.copyOf(batches);
    }

    /** 单批评分轨迹。 */
    public record BatchTrace(int index, List<Long> candidateIds, int inputTokens, boolean success,
                             String error, long elapsedMillis) {
        public BatchTrace {
            candidateIds = candidateIds == null ? List.of() : List.copyOf(candidateIds);
        }
    }
}
