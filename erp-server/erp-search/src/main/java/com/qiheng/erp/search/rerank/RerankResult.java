package com.qiheng.erp.search.rerank;

import java.util.List;

/**
 * 重排结果，按原候选顺序映射回业务 ID。
 *
 * @param model      服务返回的模型名
 * @param scores     每个候选一个分数
 * @param tookMillis 调用耗时
 */
public record RerankResult(String model, List<RerankScore> scores, long tookMillis) {
    public RerankResult {
        scores = scores == null ? List.of() : List.copyOf(scores);
    }

    /** 单候选原始相关性分数。 */
    public record RerankScore(String id, int index, double score) {
    }
}
