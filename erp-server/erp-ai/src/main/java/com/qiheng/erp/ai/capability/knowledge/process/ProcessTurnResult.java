package com.qiheng.erp.ai.capability.knowledge.process;

import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** 操作流程知识准备结果：权威 Map、版本/失效信息与轨迹（不含智能体运行时对象）。 */
public record ProcessTurnResult(Map<Long, ProcessKnowledge> existingContext,
                                Map<Long, ProcessKnowledge> processContext, Set<Long> addedIds,
                                Set<Long> invalidIds, List<String> notices, boolean stateReplace, int maxTokens,
                                int overflowTokens, ProcessTurnTrace trace) {

    public ProcessTurnResult {
        existingContext = copy(existingContext);
        processContext = copy(processContext);
        addedIds = addedIds == null ? Set.of() : Collections.unmodifiableSet(new LinkedHashSet<>(addedIds));
        invalidIds = invalidIds == null ? Set.of() : Set.copyOf(invalidIds);
        notices = notices == null ? List.of() : List.copyOf(notices);
        maxTokens = Math.max(1, maxTokens);
        overflowTokens = Math.max(0, overflowTokens);
    }

    private static Map<Long, ProcessKnowledge> copy(Map<Long, ProcessKnowledge> source) {
        if (source == null || source.isEmpty()) {
            return Map.of();
        }
        Map<Long, ProcessKnowledge> copy = new LinkedHashMap<>();
        for (Map.Entry<Long, ProcessKnowledge> entry : source.entrySet()) {
            if (entry.getKey() != null && entry.getValue() != null) {
                copy.put(entry.getKey(), entry.getValue());
            }
        }
        return Collections.unmodifiableMap(copy);
    }
}
