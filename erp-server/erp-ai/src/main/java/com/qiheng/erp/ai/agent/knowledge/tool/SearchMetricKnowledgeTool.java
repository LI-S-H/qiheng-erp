package com.qiheng.erp.ai.agent.knowledge.tool;

import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricToolOutcome;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.capability.sql.PermissionCodes;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.infrastructure.trace.AiAgentTraceRecorder;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.security.domain.dto.LoginUser;
import com.qiheng.erp.security.service.LoginUserService;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 指标知识主动搜索工具：只读，不修改共享 metricContext；按模块权限检索，
 * 按当前智能体实际可见正文和版本去重，只返回新增或版本变化的指标定义。
 */
public final class SearchMetricKnowledgeTool {

    public static final String TOOL_NAME = "search_metric_knowledge";
    private static final int MAX_QUERY_CHARS = 4000;

    private final MetricKnowledgeService service;
    private final LoginUserService users;
    private final ObjectMapper mapper;
    private final AiAgentTraceMapper traceMapper;

    public SearchMetricKnowledgeTool(MetricKnowledgeService service, LoginUserService users, ObjectMapper mapper,
                                     AiAgentTraceMapper traceMapper) {
        this.service = service;
        this.users = users;
        this.mapper = mapper;
        this.traceMapper = traceMapper;
    }

    @Tool(name = TOOL_NAME, description = "当已有指标口径不足以回答业务指标、计算公式、单位、依赖或数据取数要求时，"
            + "可传入自然语言问题、指标名称或指标 ID 检索企业指标定义。只返回当前上下文尚未展示或版本变化的指标，"
            + "已在当前上下文存在的知识只提示无需重复查看，不重复返回正文。本工具只读，不执行取数，不修改单据。")
    public String search(
            @ToolParam(description = "非空的自然语言问题、指标名称或指标 ID；不要传 userId、会话 ID、索引名或 SQL")
            String query,
            ToolContext toolContext) {
        AgentToolContext identity = ToolContextHelper.getMetadata(toolContext, AgentToolContext.CONTEXT_KEY,
                AgentToolContext.class).orElseThrow(() -> new IllegalStateException("缺少可信服务端会话上下文"));
        if (query == null || query.isBlank()) {
            return errorJson(toolContext, "query 不能为空，请传入问题、指标名称或指标 ID");
        }
        String normalized = query.strip();
        if (normalized.length() > MAX_QUERY_CHARS) {
            return errorJson(toolContext, "query 过长，请缩小到 " + MAX_QUERY_CHARS + " 字符以内");
        }
        MetricKnowledgeRuntime runtime = toolRuntime(toolContext);
        if (runtime == null) {
            runtime = MetricKnowledgeRuntime.empty(MetricKnowledgeRuntime.AGENT_MAIN);
        }
        List<String> permissions = permissions(identity.userId());
        MetricToolOutcome outcome = service.searchForTool(permissions, normalized, runtime.visibleVersions());
        var formatted = MetricToolFormatter.format(outcome, 6000, -1);
        Map<Long, Integer> shown = new LinkedHashMap<>();
        for (MetricDefinition definition : outcome.definitions()) {
            if (formatted.displayedIds().contains(definition.id())) {
                shown.put(definition.id(), definition.version());
            }
        }
        runtime.markToolShown(shown);
        recordTrace(toolContext, identity, runtime, outcome, formatted);
        return formatted.payload();
    }

    private List<String> permissions(long userId) {
        if (users == null) {
            return List.of();
        }
        LoginUser user = users.findByUserId(userId);
        return PermissionCodes.of(user);
    }

    private void recordTrace(ToolContext toolContext, AgentToolContext identity, MetricKnowledgeRuntime runtime,
                             MetricToolOutcome outcome, MetricToolFormatter.Formatted formatted) {
        if (traceMapper == null || outcome == null) {
            return;
        }
        Object runId = toolContext.getContext() == null ? null
                : toolContext.getContext().get(AgentToolContext.CURRENT_RUN_ID);
        String taskId = runId == null ? "unknown" : String.valueOf(runId);
        Map<String, Object> trace = new LinkedHashMap<>();
        trace.put("trigger", "tool");
        trace.put("status", formatted.displayedIds().isEmpty()
                ? (outcome.error() != null ? "ERROR" : outcome.alreadyPresent() ? "ALREADY_PRESENT" : "NO_HIT")
                : "OK");
        trace.put("newIds", formatted.displayedIds());
        trace.put("omittedIds", formatted.omittedIds());
        trace.put("rehitIds", outcome.rehitIds());
        trace.put("invalidIds", outcome.invalidIds());
        trace.put("warnings", outcome.warnings());
        trace.put("error", outcome.error());
        trace.put("renderedTokens", formatted.tokens());
        if (outcome.trace() != null) {
            trace.put("retrieval", outcome.trace());
        }
        new AiAgentTraceRecorder(traceMapper, mapper,
                new AiAgentTraceRecorder.Scope(identity.userId(), identity.conversationId(), taskId,
                        runtime.agentType())).record("METRIC_RETRIEVAL", trace);
    }

    private MetricKnowledgeRuntime toolRuntime(ToolContext toolContext) {
        Object raw = toolContext.getContext() == null ? null
                : toolContext.getContext().get(MetricKnowledgeRuntime.METADATA_KEY);
        if (raw instanceof MetricKnowledgeRuntime runtime) {
            return runtime;
        }
        return ToolContextHelper.getMetadata(toolContext, MetricKnowledgeRuntime.METADATA_KEY,
                MetricKnowledgeRuntime.class).orElse(null);
    }

    private String errorJson(ToolContext toolContext, String message) {
        Map<String, Object> error = new LinkedHashMap<>();
        error.put("status", "ERROR");
        error.put("message", message);
        try {
            return mapper.writeValueAsString(error);
        } catch (Exception ignored) {
            return "{\"status\":\"ERROR\",\"message\":\"工具参数错误\"}";
        }
    }
}
