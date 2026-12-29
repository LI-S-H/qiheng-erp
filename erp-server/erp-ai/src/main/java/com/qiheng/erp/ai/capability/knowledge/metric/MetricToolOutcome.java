package com.qiheng.erp.ai.capability.knowledge.metric;

import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;

import java.util.List;

/**
 * 指标知识搜索工具的业务结果：只返回当前智能体尚未可见或版本变化的新增定义。
 */
public record MetricToolOutcome(List<MetricDefinition> definitions, List<Long> rehitIds, List<Long> invalidIds,
                                List<String> warnings, String error, MetricRetrievalTrace trace) {

    public MetricToolOutcome {
        definitions = definitions == null ? List.of() : List.copyOf(definitions);
        rehitIds = rehitIds == null ? List.of() : List.copyOf(rehitIds);
        invalidIds = invalidIds == null ? List.of() : List.copyOf(invalidIds);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    public boolean alreadyPresent() {
        return error == null && definitions.isEmpty() && !rehitIds.isEmpty();
    }

    public static MetricToolOutcome unavailable(MetricRetrievalTrace trace, String error) {
        return new MetricToolOutcome(List.of(), List.of(), List.of(), List.of(), error, trace);
    }
}
