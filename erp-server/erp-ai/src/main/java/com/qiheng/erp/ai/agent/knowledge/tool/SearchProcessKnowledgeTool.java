package com.qiheng.erp.ai.agent.knowledge.tool;

import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessContextState;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessToolOutcome;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.infrastructure.trace.AiAgentTraceRecorder;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 操作流程知识主动搜索工具：仅主智能体注册；只读，不修改共享 processContext，
 * 按当前智能体实际可见正文与版本去重，支持问题/流程名称/操作名称/知识 ID 检索与补读。
 */
public final class SearchProcessKnowledgeTool {

    public static final String TOOL_NAME = "search_process_knowledge";
    private static final int MAX_QUERY_CHARS = 4000;

    private final ProcessKnowledgeService service;
    private final AiProcessKnowledgeProperties properties;
    private final ObjectMapper mapper;
    private final AiAgentTraceMapper traceMapper;

    public SearchProcessKnowledgeTool(ProcessKnowledgeService service, AiProcessKnowledgeProperties properties,
                                      ObjectMapper mapper, AiAgentTraceMapper traceMapper) {
        this.service = service;
        this.properties = properties;
        this.mapper = mapper;
        this.traceMapper = traceMapper;
    }

    @Tool(name = TOOL_NAME, description = "当已有操作流程知识不足以回答 ERP 业务流程、单据状态流转、操作条件、"
            + "操作限制或操作影响，或需要补读此前因预算省略的操作规则时，传入自然语言问题、流程名称、操作名称或知识 ID 检索。"
            + "只返回当前上下文尚未展示或版本变化的知识，已在当前上下文存在时只提示无需重复查看；不重复返回已有正文。"
            + "本工具只读，不执行任何业务操作，不修改单据、订单状态或库存，也不判断实际订单是否满足执行条件。")
    public String search(
            @ToolParam(required = false, description = "自然语言问题、流程名称或操作名称；"
                    + "至少提供 query、processNames/operationNames 或 knowledgeIds 之一。"
                    + "不要传入 userId、会话 ID、索引名、SQL 或评分") String query,
            @ToolParam(required = false, description = "可选：明确识别到的流程名称列表，用于精确召回") List<String> processNames,
            @ToolParam(required = false, description = "可选：明确识别到的操作名称列表，用于精确召回") List<String> operationNames,
            @ToolParam(required = false, description = "可选：需要按 ID 补读的知识 ID 列表") List<Long> knowledgeIds,
            ToolContext toolContext) {
        AgentToolContext identity = ToolContextHelper.getMetadata(toolContext, AgentToolContext.CONTEXT_KEY,
                AgentToolContext.class).orElseThrow(() -> new IllegalStateException("缺少可信服务端会话上下文"));
        ProcessKnowledgeRuntime runtime = toolRuntime(toolContext);
        if (runtime != null && !runtime.isMainAgent()) {
            return ProcessToolFormatter.errorPayload("search_process_knowledge 仅供主智能体使用",
                    runtime.availableTokens());
        }
        boolean hasQuery = query != null && !query.isBlank();
        List<Long> ids = knowledgeIds == null ? List.of() : knowledgeIds;
        boolean hasNames = processNames != null && processNames.stream().anyMatch(name -> name != null && !name.isBlank())
                || operationNames != null && operationNames.stream().anyMatch(name -> name != null && !name.isBlank());
        if (!hasQuery && ids.isEmpty() && !hasNames) {
            return ProcessToolFormatter.errorPayload("query、流程/操作名称与 knowledgeIds 不能同时为空",
                    availableTokens(runtime));
        }
        String normalized = hasQuery ? query.strip() : null;
        if (normalized != null && normalized.length() > MAX_QUERY_CHARS) {
            return ProcessToolFormatter.errorPayload("query 过长，请缩小到 " + MAX_QUERY_CHARS + " 字符以内",
                    availableTokens(runtime));
        }
        if (processNames != null && processNames.size() > 20
                || operationNames != null && operationNames.size() > 20
                || ids.size() > 20) {
            return ProcessToolFormatter.errorPayload("名称或知识 ID 数量过多，请减少后重试", availableTokens(runtime));
        }
        if (runtime == null) {
            runtime = fallbackRuntime(toolContext);
        }
        ProcessToolOutcome outcome = service.searchForTool(normalized, ids, processNames, operationNames,
                runtime.visibleVersions());
        if (outcome == null) {
            outcome = ProcessToolOutcome.unavailable(null, "流程知识检索结果为空");
        }
        var formatted = ProcessToolFormatter.format(outcome, properties.context().toolMaxTokens(),
                runtime.availableTokens());
        Map<Long, Integer> shown = new LinkedHashMap<>();
        for (ProcessKnowledge document : outcome.documents()) {
            if (formatted.displayedIds().contains(document.id())) {
                shown.put(document.id(), document.version());
            }
        }
        runtime.markToolShown(shown);
        recordTrace(toolContext, identity, runtime, outcome, formatted);
        return formatted.payload();
    }

    private int availableTokens(ProcessKnowledgeRuntime runtime) {
        return runtime == null ? -1 : runtime.availableTokens();
    }

    private ProcessKnowledgeRuntime fallbackRuntime(ToolContext toolContext) {
        Object raw = ToolContextHelper.getState(toolContext)
                .map(state -> state.data().get(ProcessKnowledgeRuntime.STATE_KEY)).orElse(null);
        Map<Long, ProcessKnowledge> knowledge = ProcessContextState.read(raw, mapper);
        return new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN, knowledge,
                properties.context().maxTokens(), properties.context().overflowTokens(), List.of(), false,
                java.util.Set.of(), java.util.Set.of(), List.of());
    }

    private void recordTrace(ToolContext toolContext, AgentToolContext identity, ProcessKnowledgeRuntime runtime,
                             ProcessToolOutcome outcome, ProcessToolFormatter.Formatted formatted) {
        if (traceMapper == null) {
            return;
        }
        Object runId = toolContext.getContext() == null ? null
                : toolContext.getContext().get(AgentToolContext.CURRENT_RUN_ID);
        String taskId = runId == null ? "unknown" : String.valueOf(runId);
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("trigger", "tool");
        trace.put("status", statusOf(outcome, formatted));
        trace.put("newIds", formatted.displayedIds());
        trace.put("omittedIds", formatted.omittedIds());
        trace.put("rehitIds", outcome == null ? List.of() : outcome.rehitIds());
        trace.put("invalidIds", outcome == null ? List.of() : outcome.invalidIds());
        trace.put("warnings", outcome == null ? List.of() : outcome.warnings());
        trace.put("error", outcome == null ? null : outcome.error());
        trace.put("renderedTokens", formatted.tokens());
        new AiAgentTraceRecorder(traceMapper, mapper,
                new AiAgentTraceRecorder.Scope(identity.userId(), identity.conversationId(), taskId,
                        runtime.agentType())).record("PROCESS_RETRIEVAL", trace);
    }

    private static String statusOf(ProcessToolOutcome outcome, ProcessToolFormatter.Formatted formatted) {
        if (outcome.error() != null) {
            return KnowledgeToolStatus.ERROR.name();
        }
        if (!formatted.displayedIds().isEmpty()) {
            return KnowledgeToolStatus.OK.name();
        }
        if (!outcome.documents().isEmpty()) {
            return KnowledgeToolStatus.OK.name();
        }
        if (!outcome.rehitIds().isEmpty()) {
            return KnowledgeToolStatus.ALREADY_PRESENT.name();
        }
        return KnowledgeToolStatus.NO_HIT.name();
    }

    private ProcessKnowledgeRuntime toolRuntime(ToolContext toolContext) {
        Object raw = toolContext.getContext() == null ? null
                : toolContext.getContext().get(ProcessKnowledgeRuntime.METADATA_KEY);
        if (raw instanceof ProcessKnowledgeRuntime runtime) {
            return runtime;
        }
        return ToolContextHelper.getMetadata(toolContext, ProcessKnowledgeRuntime.METADATA_KEY,
                ProcessKnowledgeRuntime.class).orElse(null);
    }
}
