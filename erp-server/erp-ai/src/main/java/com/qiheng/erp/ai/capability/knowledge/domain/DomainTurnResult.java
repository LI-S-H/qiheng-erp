package com.qiheng.erp.ai.capability.knowledge.domain;

import java.util.Map;

/** 新用户轮或恢复复核后的领域知识结果。 */
public record DomainTurnResult(Map<Long, DomainKnowledgeBlock> domainContext, DomainKnowledgeRuntime runtime,
                               DomainTurnTrace trace) {

    public DomainTurnResult {
        domainContext = domainContext == null ? Map.of()
                : java.util.Collections.unmodifiableMap(new java.util.LinkedHashMap<>(domainContext));
    }
}
