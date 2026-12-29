package com.qiheng.erp.ai.capability.knowledge.process;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 流程前置判断及改写结果；协议异常和强制搜索误判 false 时降级为原句检索。
 */
public record ProcessQueryDecision(boolean needRetrieval, String rewrittenQuery, List<String> processNames,
                                   List<String> operationNames, boolean degraded, String error,
                                   long elapsedMillis, String model, int historyTurns) {

    public ProcessQueryDecision {
        processNames = processNames == null ? List.of() : List.copyOf(processNames);
        operationNames = operationNames == null ? List.of() : List.copyOf(operationNames);
    }

    public static ProcessQueryDecision noRetrieval(String model, long elapsed, int historyTurns) {
        return new ProcessQueryDecision(false, null, List.of(), List.of(), false, null, elapsed, model,
                historyTurns);
    }

    public static ProcessQueryDecision retrieve(String rewrittenQuery, List<String> processNames,
                                                List<String> operationNames, boolean degraded, String error,
                                                String model, long elapsed, int historyTurns) {
        return new ProcessQueryDecision(true, rewrittenQuery, processNames, operationNames, degraded, error,
                elapsed, model, historyTurns);
    }

    public static List<String> cleanNames(List<String> names, int maxItems, int maxLength) {
        if (names == null) {
            return List.of();
        }
        Set<String> result = new LinkedHashSet<>();
        for (String name : names) {
            if (name == null) {
                continue;
            }
            String text = name.strip();
            if (text.isEmpty()) {
                continue;
            }
            if (text.length() > maxLength) {
                text = text.substring(0, maxLength);
            }
            result.add(text);
            if (result.size() >= maxItems) {
                break;
            }
        }
        return List.copyOf(new ArrayList<>(result));
    }

    /** 合并后的名称精确匹配候选值，保持顺序去重。 */
    public List<String> exactNames() {
        Set<String> result = new LinkedHashSet<>();
        result.addAll(processNames);
        result.addAll(operationNames);
        return List.copyOf(result);
    }
}
