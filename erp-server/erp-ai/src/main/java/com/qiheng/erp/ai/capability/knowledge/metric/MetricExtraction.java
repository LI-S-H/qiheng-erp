package com.qiheng.erp.ai.capability.knowledge.metric;

import java.util.List;

/**
 * 指标检索决策。只有明确跳过才丢弃原句召回，空词表仍可需要原句检索。
 *
 * @param metrics 指标名称候选
 * @param keywords 扩展业务关键词
 * @param needRetrieval 是否继续本轮自动检索和评分
 */
public record MetricExtraction(List<String> metrics, List<String> keywords, boolean needRetrieval) {

    public static final MetricExtraction EMPTY = new MetricExtraction(List.of(), List.of(), true);

    public MetricExtraction {
        metrics = metrics == null ? List.of() : List.copyOf(metrics);
        keywords = keywords == null ? List.of() : List.copyOf(keywords);
    }

    public boolean isEmpty() {
        return metrics.isEmpty() && keywords.isEmpty();
    }
}
