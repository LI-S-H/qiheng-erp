package com.qiheng.erp.ai.capability.knowledge.domain;

import java.util.List;

/**
 * 领域知识实际渲染轨迹，写入 DOMAIN_INJECTION；区分会话 Map 与模型实际看到的块，
 * 不记录整份 System 或向量。
 */
public record DomainInjectionTrace(String runId, String agentType, List<Long> mapIds, List<Long> addedIds,
                                   List<Long> upgradedIds, List<Long> rehitIds, List<Long> toolShownIds,
                                   List<Long> renderedIds, List<Long> omittedIds, int renderedTokens,
                                   boolean overflowUsed, String renderedTextHash) {

    public DomainInjectionTrace {
        mapIds = mapIds == null ? List.of() : List.copyOf(mapIds);
        addedIds = addedIds == null ? List.of() : List.copyOf(addedIds);
        upgradedIds = upgradedIds == null ? List.of() : List.copyOf(upgradedIds);
        rehitIds = rehitIds == null ? List.of() : List.copyOf(rehitIds);
        toolShownIds = toolShownIds == null ? List.of() : List.copyOf(toolShownIds);
        renderedIds = renderedIds == null ? List.of() : List.copyOf(renderedIds);
        omittedIds = omittedIds == null ? List.of() : List.copyOf(omittedIds);
    }

    public static DomainInjectionTrace from(String runId, DomainKnowledgeRuntime runtime) {
        if (runtime == null) {
            return new DomainInjectionTrace(runId, DomainKnowledgeRuntime.AGENT_MAIN, List.of(), List.of(),
                    List.of(), List.of(), List.of(), List.of(), List.of(), 0, false, null);
        }
        var rendered = runtime.rendered();
        return new DomainInjectionTrace(runId, runtime.agentType(), List.copyOf(runtime.blocks().keySet()),
                List.copyOf(runtime.addedIds()), List.copyOf(runtime.upgradedIds()),
                List.copyOf(runtime.rehitIds()), List.copyOf(runtime.toolShownIds()),
                rendered.includedIds(), rendered.omittedIds(), rendered.tokens(), rendered.overflowUsed(),
                com.qiheng.erp.search.domain.KnowledgeTextUtils.sha256(rendered.text()));
    }
}
