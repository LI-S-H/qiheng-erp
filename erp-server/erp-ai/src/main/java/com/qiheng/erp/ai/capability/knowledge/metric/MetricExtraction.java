package com.qiheng.erp.ai.capability.knowledge.metric;

import java.util.List;

/**
 * 本地小模型提取结果：指标名称候选和扩展业务关键词，均允许为空。
 */
public record MetricExtraction(List<String> metrics, List<String> keywords) {

    public static final MetricExtraction EMPTY = new MetricExtraction(List.of(), List.of());

    public MetricExtraction {
        metrics = metrics == null ? List.of() : List.copyOf(metrics);
        keywords = keywords == null ? List.of() : List.copyOf(keywords);
    }

    public boolean isEmpty() {
        return metrics.isEmpty() && keywords.isEmpty();
    }
}
