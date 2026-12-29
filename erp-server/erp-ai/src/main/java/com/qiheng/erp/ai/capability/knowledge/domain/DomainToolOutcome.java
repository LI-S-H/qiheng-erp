package com.qiheng.erp.ai.capability.knowledge.domain;

import java.util.List;

/** 只返回本次工具命中和轨迹，工具没有替换会话快照的通道。 */
public record DomainToolOutcome(List<DomainKnowledgeBlock> resultBlocks, DomainTurnTrace trace,
                                List<String> warnings, String message, String error, boolean serviceUnavailable) {
    public DomainToolOutcome {
        resultBlocks = resultBlocks == null ? List.of() : List.copyOf(resultBlocks);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    public static DomainToolOutcome unavailable(DomainTurnTrace trace, String error) {
        return new DomainToolOutcome(List.of(), trace, List.of(), null, error, true);
    }
}
