package com.qiheng.erp.ai.capability.knowledge.process;

import java.util.List;

/** 一轮操作流程知识准备轨迹：前置判断、检索、MySQL 复核与新增/重命中/失效结果及阶段耗时。 */
public record ProcessTurnTrace(String trigger, ProcessQueryDecision decision, ProcessRetrievalTrace retrieval,
                               List<Long> addedIds, List<Long> rehitIds, List<Long> invalidIds,
                               List<String> warnings, long elapsedMillis, StageTiming stageTiming) {

    public ProcessTurnTrace {
        addedIds = addedIds == null ? List.of() : List.copyOf(addedIds);
        rehitIds = rehitIds == null ? List.of() : List.copyOf(rehitIds);
        invalidIds = invalidIds == null ? List.of() : List.copyOf(invalidIds);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
        stageTiming = stageTiming == null ? StageTiming.EMPTY : stageTiming;
    }

    /** 兼容旧调用方的无阶段耗时构造。 */
    public ProcessTurnTrace(String trigger, ProcessQueryDecision decision, ProcessRetrievalTrace retrieval,
                            List<Long> addedIds, List<Long> rehitIds, List<Long> invalidIds,
                            List<String> warnings, long elapsedMillis) {
        this(trigger, decision, retrieval, addedIds, rehitIds, invalidIds, warnings, elapsedMillis, StageTiming.EMPTY);
    }

    /** 同一轮准备中 MySQL 复核与候选回查的阶段耗时。 */
    public record StageTiming(long recheckMillis, long loadMillis) {
        public static final StageTiming EMPTY = new StageTiming(0, 0);

        public StageTiming {
            recheckMillis = Math.max(0, recheckMillis);
            loadMillis = Math.max(0, loadMillis);
        }
    }
}
