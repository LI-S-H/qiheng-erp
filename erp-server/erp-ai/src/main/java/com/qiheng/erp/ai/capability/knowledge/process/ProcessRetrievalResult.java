package com.qiheng.erp.ai.capability.knowledge.process;

import java.util.List;

/** 流程知识检索结果：通过相关性过滤且非当前可见版本的新候选、重命中 ID 与轨迹。 */
public record ProcessRetrievalResult(List<ProcessRetrievedCandidate> passed, List<Long> rehitIds,
                                     List<String> warnings, boolean unavailable, ProcessRetrievalTrace trace) {

    public ProcessRetrievalResult {
        passed = passed == null ? List.of() : List.copyOf(passed);
        rehitIds = rehitIds == null ? List.of() : List.copyOf(rehitIds);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }
}
