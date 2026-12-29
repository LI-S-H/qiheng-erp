package com.qiheng.erp.ai.capability.knowledge.process;

import java.util.List;

/** 一轮操作流程知识准备轨迹：前置判断、检索、MySQL 复核与新增/重命中/失效结果。 */
public record ProcessTurnTrace(String trigger, ProcessQueryDecision decision, ProcessRetrievalTrace retrieval,
                               List<Long> addedIds, List<Long> rehitIds, List<Long> invalidIds,
                               List<String> warnings, long elapsedMillis) {

    public ProcessTurnTrace {
        addedIds = addedIds == null ? List.of() : List.copyOf(addedIds);
        rehitIds = rehitIds == null ? List.of() : List.copyOf(rehitIds);
        invalidIds = invalidIds == null ? List.of() : List.copyOf(invalidIds);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }
}
