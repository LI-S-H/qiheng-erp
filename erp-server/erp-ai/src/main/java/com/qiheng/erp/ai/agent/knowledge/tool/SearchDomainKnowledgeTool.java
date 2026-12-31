package com.qiheng.erp.ai.agent.knowledge.tool;

import com.qiheng.erp.ai.capability.knowledge.domain.DomainTurnTrace;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainToolOutcome;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeBlock;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainContextState;
import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.infrastructure.trace.AiAgentTraceRecorder;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 领域知识主动搜索工具：只接受自然语言 query，强制走领域判断/改写、四路召回和评分，
 * 已展示知识仅用于去重，不回写会话；不接收 userId、权限、会话 ID 或索引名。
 */
public final class SearchDomainKnowledgeTool {

    public static final String TOOL_NAME = "search_domain_knowledge";
    private static final int MAX_QUERY_CHARS = 4000;

    private final DomainKnowledgeService service;
    private final AiDomainKnowledgeProperties properties;
    private final ObjectMapper mapper;
    private final AiAgentTraceMapper traceMapper;

    public SearchDomainKnowledgeTool(DomainKnowledgeService service, AiDomainKnowledgeProperties properties,
                                     ObjectMapper mapper, AiAgentTraceMapper traceMapper) {
        this.service = service;
        this.properties = properties;
        this.mapper = mapper;
        this.traceMapper = traceMapper;
    }

    @Tool(name = TOOL_NAME, description = "当已有领域知识不足以回答业务概念、机制、原因、影响、风险、管理原则、"
            + "优化建议或跨业务关系问题时，用一句自然语言检索更多 ERP 领域业务知识。返回知识块（含块 ID、标题和正文）"
            + "及因预算未展开的块 ID；仅返回尚未展示的知识，不执行取数。未展开的块可调用 read_domain_knowledge 按 ID 补读。"
            + "不得用于取数、创建或修改单据。")
    public String search(
            @ToolParam(description = "非空的自然语言业务问题或检索语句，保留业务对象、方向、条件和分析目的；"
                    + "不要传 userId、会话 ID、索引名或 SQL") String query,
            ToolContext toolContext) {
        AgentToolContext identity = ToolContextHelper.getMetadata(toolContext, AgentToolContext.CONTEXT_KEY,
                AgentToolContext.class).orElseThrow(() -> new IllegalStateException("缺少可信服务端会话上下文"));
        if (query == null || query.isBlank()) {
            return errorJson(toolContext, "query 不能为空，请传入一句自然语言业务问题");
        }
        String normalized = query.strip();
        if (normalized.length() > MAX_QUERY_CHARS) {
            return errorJson(toolContext, "query 过长，请缩小到 " + MAX_QUERY_CHARS + " 字符以内");
        }
        DomainKnowledgeRuntime runtime = toolRuntime(toolContext);
        Map<Long, DomainKnowledgeBlock> current = toolSessionMap(toolContext, runtime);
        if (runtime == null) {
            runtime = new DomainKnowledgeRuntime(DomainKnowledgeRuntime.AGENT_MAIN, current,
                    properties.context().maxTokens(), properties.context().overflowTokens(), List.of(), false,
                    Set.of(), Set.of(), Set.of());
        }
        DomainToolOutcome outcome = service.searchForToolByRefs(normalized, runtime.visibleReferences());
        var formatted = DomainToolFormatter.formatSearch(normalized, outcome,
                properties.context().toolMaxTokens(), runtime.availableTokens());
        runtime.rememberToolResults(outcome.resultBlocks().stream()
                .filter(block -> formatted.displayedIds().contains(block.id())
                        || formatted.omittedIds().contains(block.id())).toList());
        runtime.markToolShown(formatted.displayedIds());
        recordRetrievalTrace(toolContext, identity, runtime, outcome.trace());
        return formatted.payload();
    }

    private void recordRetrievalTrace(ToolContext toolContext, AgentToolContext identity,
                                      DomainKnowledgeRuntime runtime, DomainTurnTrace trace) {
        if (traceMapper == null || trace == null) {
            return;
        }
        Object runId = toolContext.getContext() == null ? null
                : toolContext.getContext().get(AgentToolContext.CURRENT_RUN_ID);
        String taskId = runId == null ? "unknown" : String.valueOf(runId);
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


    private String errorJson(ToolContext toolContext, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("status", "ERROR");
        error.put("trigger", "tool");
        error.put("error", message);
        try {
            return DomainToolFormatter.limitError(mapper.writeValueAsString(error), toolRuntime(toolContext));
        } catch (Exception ignored) {
            return "{\"status\":\"ERROR\",\"error\":\"工具参数错误\"}";
        }
    }
}
