package com.qiheng.erp.ai.capability.knowledge.metric;

import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;

import java.util.Map;

/** 一轮指标知识准备结果：会话 Map、渲染运行时上下文和检索轨迹。 */
public record MetricTurnResult(Map<Long, MetricDefinition> metricContext, MetricKnowledgeRuntime runtime,
                               MetricRetrievalTrace trace) {
    public MetricTurnResult {
        metricContext = MetricKnowledgeRuntime.sorted(metricContext);
    }
}
