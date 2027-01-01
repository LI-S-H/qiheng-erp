package com.qiheng.erp.ai.capability.knowledge.metric;

import java.util.List;

/**
 * ES 检索返回的候选指标投影。
 */
public record MetricCandidate(Long id, String name, List<String> aliases, List<String> keywords,
                              String description, Integer version) {

    public MetricCandidate {
        aliases = aliases == null ? List.of() : List.copyOf(aliases);
        keywords = keywords == null ? List.of() : List.copyOf(keywords);
    }
}
