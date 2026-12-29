package com.qiheng.erp.ai.capability.knowledge.process;

import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;

import java.util.List;

/**
 * 流程知识搜索工具结果：只返回当前可见版本之外的新增/更新完整文档，或重命中与失效 ID；
 * 不携带检索分数供工具层展示。
 */
public record ProcessToolOutcome(List<ProcessKnowledge> documents, List<Long> rehitIds, List<Long> invalidIds,
                                 String error, List<String> warnings) {

    public ProcessToolOutcome {
        documents = documents == null ? List.of() : List.copyOf(documents);
        rehitIds = rehitIds == null ? List.of() : List.copyOf(rehitIds);
        invalidIds = invalidIds == null ? List.of() : List.copyOf(invalidIds);
        warnings = warnings == null ? List.of() : List.copyOf(warnings);
    }

    public static ProcessToolOutcome unavailable(String warnings, String error) {
        return new ProcessToolOutcome(List.of(), List.of(), List.of(), error,
                warnings == null ? List.of() : List.of(warnings));
    }
}
