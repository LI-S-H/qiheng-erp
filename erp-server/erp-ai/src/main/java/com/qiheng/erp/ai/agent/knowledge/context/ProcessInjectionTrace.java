package com.qiheng.erp.ai.agent.knowledge.context;

import java.util.List;

/**
 * 操作流程知识实际渲染轨迹，写入 PROCESS_INJECTION；区分权威 Map 与模型实际看到的正文，
 * 不记录完整 System 文本或向量。
 */
public record ProcessInjectionTrace(String runId, String agentType, List<Long> mapIds, List<Long> addedIds,
                                    List<Long> rehitIds, List<Long> toolShownIds, List<Long> renderedIds,
                                    List<Long> omittedIds, int renderedTokens, boolean overflowUsed,
                                    String renderedTextHash) {

    public ProcessInjectionTrace {
        mapIds = mapIds == null ? List.of() : List.copyOf(mapIds);
        addedIds = addedIds == null ? List.of() : List.copyOf(addedIds);
        rehitIds = rehitIds == null ? List.of() : List.copyOf(rehitIds);
        toolShownIds = toolShownIds == null ? List.of() : List.copyOf(toolShownIds);
        renderedIds = renderedIds == null ? List.of() : List.copyOf(renderedIds);
        omittedIds = omittedIds == null ? List.of() : List.copyOf(omittedIds);
    }

    public static ProcessInjectionTrace from(String runId, ProcessKnowledgeRuntime runtime) {
        if (runtime == null) {
            return new ProcessInjectionTrace(runId, ProcessKnowledgeRuntime.AGENT_MAIN, List.of(), List.of(),
                    List.of(), List.of(), List.of(), List.of(), 0, false, null);
        }
        var rendered = runtime.rendered();
        return new ProcessInjectionTrace(runId, runtime.agentType(),
                List.copyOf(runtime.contextMap().keySet()), List.copyOf(runtime.addedIds()),
                List.copyOf(runtime.rehitIds()), List.copyOf(runtime.toolShownIds()), rendered.includedIds(),
                rendered.omittedIds(), rendered.tokens(), rendered.overflowUsed(),
                com.qiheng.erp.search.domain.KnowledgeTextUtils.sha256(rendered.text()));
    }
}
