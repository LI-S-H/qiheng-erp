package com.qiheng.erp.ai.capability.knowledge.domain;

import java.util.List;

/** read_domain_knowledge 的批量读取结果。 */
public record DomainReadResult(List<DomainKnowledgeBlock> blocks, List<Long> invalidIds, String error) {

    public DomainReadResult {
        blocks = blocks == null ? List.of() : List.copyOf(blocks);
        invalidIds = invalidIds == null ? List.of() : List.copyOf(invalidIds);
    }
}
