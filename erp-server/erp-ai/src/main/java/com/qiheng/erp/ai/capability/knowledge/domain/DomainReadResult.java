package com.qiheng.erp.ai.capability.knowledge.domain;

import java.util.List;
import java.util.Map;

/** read_domain_knowledge 的批量读取结果，附带本轮把旧子块 ID 解析到父块的可信映射。 */
public record DomainReadResult(List<DomainKnowledgeBlock> blocks, List<Long> invalidIds, String error,
                               Map<Long, Long> resolvedUpgradeMappings) {

    public DomainReadResult {
        blocks = blocks == null ? List.of() : List.copyOf(blocks);
        invalidIds = invalidIds == null ? List.of() : List.copyOf(invalidIds);
        resolvedUpgradeMappings = resolvedUpgradeMappings == null ? Map.of() : Map.copyOf(resolvedUpgradeMappings);
    }

    public DomainReadResult(List<DomainKnowledgeBlock> blocks, List<Long> invalidIds, String error) {
        this(blocks, invalidIds, error, Map.of());
    }
}
