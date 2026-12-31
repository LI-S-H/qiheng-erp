package com.qiheng.erp.ai.agent.knowledge.tool;

import com.qiheng.erp.ai.capability.knowledge.domain.DomainReadResult;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeBlock;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainContextState;
import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainBlockReference;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.infrastructure.trace.AiAgentTraceRecorder;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 按 ID 补读当前会话已有或提示的领域知识块；批量复核 MySQL 当前版本，不调用 ES、向量化或评分。
 */
public final class ReadDomainKnowledgeTool {

    public static final String TOOL_NAME = "read_domain_knowledge";
    private static final int MAX_IDS = 5;

    private final DomainKnowledgeService service;
    private final AiDomainKnowledgeProperties properties;
    private final ObjectMapper mapper;
    private final AiAgentTraceMapper traceMapper;

    public ReadDomainKnowledgeTool(DomainKnowledgeService service, AiDomainKnowledgeProperties properties,
                                   ObjectMapper mapper, AiAgentTraceMapper traceMapper) {
        this.service = service;
        this.properties = properties;
        this.mapper = mapper;
        this.traceMapper = traceMapper;
    }

    @Tool(name = TOOL_NAME, description = "读取当前会话已经检索到并提示但尚未展示正文的领域知识块。"
            + "只接受当前会话已有或补充提示中列出的块 ID；无关或失效 ID 会被拒绝，应改用 search_domain_knowledge 重新搜索。"
            + "本工具只按 ID 回查当前版本，不重新检索。")
    public String read(
            @ToolParam(description = "非空且不重复的正整数块 ID 数组，一次最多 5 个；只能来自当前会话已有知识或领域知识补充提示")
            List<Long> blockIds,
            ToolContext toolContext) {
        AgentToolContext identity = ToolContextHelper.getMetadata(toolContext, AgentToolContext.CONTEXT_KEY,
                AgentToolContext.class).orElseThrow(() -> new IllegalStateException("缺少可信服务端会话上下文"));
        if (blockIds == null || blockIds.isEmpty()) {
            return errorJson(toolContext, "blockIds 不能为空，请传入当前会话提示的知识 ID");
        }
        if (blockIds.size() > MAX_IDS) {
            return errorJson(toolContext, "blockIds 一次最多 " + MAX_IDS + " 个");
        }
        DomainKnowledgeRuntime runtime = toolRuntime(toolContext);
        Map<Long, DomainKnowledgeBlock> current = toolSessionMap(toolContext, runtime);
        if (runtime == null) {
            runtime = new DomainKnowledgeRuntime(DomainKnowledgeRuntime.AGENT_MAIN, current,
                    properties.context().maxTokens(), properties.context().overflowTokens(), List.of(), false,
                    Set.of(), Set.of(), Set.of());
        }
        long started = System.nanoTime();
        DomainReadResult result = service.readBlocks(blockIds, current, runtime.references(),
                runtime.upgradedMappings());
        runtime.recordUpgradeMapping(result.resolvedUpgradeMappings());
        Map<Long, com.qiheng.erp.ai.capability.knowledge.domain.DomainBlockReference> visible =
                runtime.visibleReferences();
        List<DomainKnowledgeBlock> fresh = new ArrayList<>();
        int duplicates = 0;
        for (DomainKnowledgeBlock block : result.blocks()) {
            var reference = visible.get(block.id());
            if (reference != null && reference.version() == block.documentVersion()
                    && java.util.Objects.equals(reference.hash(), block.contentHash())) {
                duplicates++;
            } else {
                fresh.add(block);
            }
        }
        if (fresh.isEmpty() && duplicates > 0) {
            Map<String, Object> present = new LinkedHashMap<>();
            present.put("status", KnowledgeToolStatus.ALREADY_PRESENT.name());
            present.put("message", KnowledgeToolStatus.ALREADY_PRESENT_MESSAGE);
            try {
                return mapper.writeValueAsString(present);
            } catch (Exception error) {
                return "{\"status\":\"ALREADY_PRESENT\",\"message\":\""
                        + KnowledgeToolStatus.ALREADY_PRESENT_MESSAGE + "\"}";
            }
        }
        DomainReadResult filtered = new DomainReadResult(fresh, result.invalidIds(), result.error(),
                result.resolvedUpgradeMappings());
        var formatted = DomainToolFormatter.formatRead(filtered,
                properties.context().toolMaxTokens(), runtime.availableTokens());
        runtime.markToolShown(formatted.displayedIds());
        recordReadTrace(toolContext, identity, runtime, blockIds, filtered, formatted, elapsed(started));
        return formatted.payload();
    }

    private void recordReadTrace(ToolContext toolContext, AgentToolContext identity,
                                 DomainKnowledgeRuntime runtime, List<Long> requestedIds,
                                 DomainReadResult result, DomainToolFormatter.Formatted formatted,
                                 long elapsedMillis) {
        if (traceMapper == null) {
            return;
        }
        Object runId = toolContext.getContext() == null ? null
                : toolContext.getContext().get(AgentToolContext.CURRENT_RUN_ID);
        String taskId = runId == null ? "unknown" : String.valueOf(runId);
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("trigger", "read_tool");
        trace.put("requestedIds", requestedIds);
        trace.put("readIds", formatted.displayedIds());
        trace.put("omittedIds", formatted.omittedIds());
        trace.put("invalidIds", result.invalidIds());
        trace.put("error", result.error());
        trace.put("renderedTokens", formatted.tokens());
        trace.put("elapsedMillis", elapsedMillis);
        new AiAgentTraceRecorder(traceMapper, mapper,
                new AiAgentTraceRecorder.Scope(identity.userId(), identity.conversationId(), taskId,
                        runtime.agentType())).record("DOMAIN_RETRIEVAL", trace);
    }

    private DomainKnowledgeRuntime toolRuntime(ToolContext toolContext) {
        Object raw = toolContext.getContext() == null ? null
                : toolContext.getContext().get(DomainKnowledgeRuntime.METADATA_KEY);
        if (raw instanceof DomainKnowledgeRuntime runtime) {
            return runtime;
        }
        return ToolContextHelper.getMetadata(toolContext, DomainKnowledgeRuntime.METADATA_KEY,
                DomainKnowledgeRuntime.class).orElse(null);
    }

    private Map<Long, DomainKnowledgeBlock> toolSessionMap(ToolContext toolContext,
                                                           DomainKnowledgeRuntime runtime) {
        if (runtime != null) {
            return runtime.blocks();
        }
        Object raw = ToolContextHelper.getState(toolContext)
                .map(state -> state.data().get(DomainKnowledgeRuntime.STATE_KEY)).orElse(null);
        return DomainContextState.read(raw, mapper);
    }


    private long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    private String errorJson(ToolContext toolContext, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("status", "ERROR");
        error.put("trigger", "read_tool");
        error.put("error", message);
        try {
            return DomainToolFormatter.limitError(mapper.writeValueAsString(error), toolRuntime(toolContext));
        } catch (Exception ignored) {
            return "{\"status\":\"ERROR\",\"error\":\"工具参数错误\"}";
        }
    }
}
