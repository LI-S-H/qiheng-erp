package com.qiheng.erp.ai.capability.knowledge.metric;

import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * 一轮指标知识准备结果：业务层只返回权威数据、版本与轨迹，渲染运行时由智能体接入层构建。
 */
public record MetricTurnResult(
        Map<Long, MetricDefinition> existingContext,
        Map<Long, MetricDefinition> metricContext,
        Set<Long> addedIds,
        Set<Long> invalidIds,
        List<String> notices,
        boolean stateReplace,
        AuthorizedSchemaSnapshot authorizedSchema,
        int maxContextTokens,
        int overflowTokens,
        boolean tableOnlyAuthorization,
        AuthorizedSchemaSnapshot catalog,
        MetricRetrievalTrace trace) {

    public MetricTurnResult {
        existingContext = sorted(existingContext);
        metricContext = sorted(metricContext);
        addedIds = addedIds == null ? Set.of()
                : Collections.unmodifiableSet(new LinkedHashSet<>(addedIds));
        invalidIds = invalidIds == null ? Set.of() : Set.copyOf(invalidIds);
        notices = notices == null ? List.of() : List.copyOf(notices);
    }

    public static Map<Long, MetricDefinition> sorted(Map<Long, MetricDefinition> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<Long, MetricDefinition> ordered = new TreeMap<>();
        for (Map.Entry<Long, MetricDefinition> entry : source.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                ordered.put(entry.getKey(), entry.getValue());
            }
        }
        return Collections.unmodifiableMap(new LinkedHashMap<>(ordered));
    }
}
