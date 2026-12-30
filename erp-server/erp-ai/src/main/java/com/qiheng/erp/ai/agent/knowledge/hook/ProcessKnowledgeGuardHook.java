package com.qiheng.erp.ai.agent.knowledge.hook;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.hook.HookPosition;
import com.alibaba.cloud.ai.graph.agent.hook.HookPositions;
import com.alibaba.cloud.ai.graph.agent.hook.ModelHook;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.knowledge.context.KnowledgeOmissionState;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.guard.ProcessGuardResult;
import com.qiheng.erp.ai.agent.knowledge.guard.ProcessKnowledgeGuard;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.infrastructure.trace.AiAgentTraceRecorder;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.ai.shared.text.TokenEstimator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 模型产出业务写工具调用后、人工确认与执行前的知识门禁 Hook。
 *
 * <p>排在权限校验（90）之后、HITL（0）之前：规则缺失或版本过期时直接写回
 * NEED_PREREQUISITE_KNOWLEDGE ToolResponse，不进入人工确认也不执行业务；受控补充的规则
 * 与本轮临时记录同时写回状态。查询/知识/分析工具不参与门禁。</p>
 */
@HookPositions({HookPosition.AFTER_MODEL})
public final class ProcessKnowledgeGuardHook extends ModelHook {

    private static final Logger log = LoggerFactory.getLogger(ProcessKnowledgeGuardHook.class);

    private final ProcessKnowledgeGuard guard;
    private final ObjectMapper mapper;
    private final AiAgentTraceMapper traceMapper;

    public ProcessKnowledgeGuardHook(ProcessKnowledgeGuard guard, ObjectMapper mapper,
                                     AiAgentTraceMapper traceMapper) {
        this.guard = guard;
        this.mapper = mapper;
        this.traceMapper = traceMapper;
    }

    @Override
    public CompletableFuture<Map<String, Object>> afterModel(OverAllState state, RunnableConfig config) {
        List<AssistantMessage.ToolCall> allCalls = findToolCalls(state);
        if (allCalls.isEmpty() || allCalls.stream().noneMatch(call -> guard.isWriteTool(call.name()))) {
            return CompletableFuture.completedFuture(Map.of());
        }
        ProcessKnowledgeRuntime runtime = ProcessKnowledgeRuntime.fromConfig(config);
        if (runtime == null) {
            runtime = guard.runtimeFromState(state.data(), mapper);
        }
        String runId = config == null ? "" : config.metadata("runId").map(String::valueOf).orElse("");
        Map<String, ProcessGuardResult> results = new LinkedHashMap<>();
        boolean anyBlocked = false;
        for (AssistantMessage.ToolCall call : allCalls) {
            if (!guard.isWriteTool(call.name())) {
                continue;
            }
            ProcessGuardResult result = guard.check(call.name(), parseArguments(call.arguments()), runtime, runId);
            results.put(call.id(), result);
            recordTrace(config, call, result, runtime);
            if (!result.allowed()) {
                anyBlocked = true;
            }
        }
        Map<String, Object> update = new LinkedHashMap<>();
        // 复核失败/降级时禁止用空运行时覆盖历史 Checkpoint 的流程知识。
        boolean persistState = runtime.stateReplace();
        if (persistState) {
            runtime.cleanGuardTempExceptRunId(runId);
            update.put(ProcessKnowledgeRuntime.STATE_KEY, runtime.stateContextMap());
            update.put(ProcessKnowledgeRuntime.GUARD_TEMP_STATE_KEY, runtime.guardTempStateMap());
        }
        List<Long> admittedIds = results.values().stream()
                .flatMap(result -> result.admittedRules().stream())
                .map(com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge::id).toList();
        // 降级/复核失败时不会持久化准入规则，也不能提前清理省略记录，否则会与 Checkpoint 状态不一致。
        if (persistState && !admittedIds.isEmpty() && config != null) {
            Object rawOmission = config.metadata(KnowledgeOmissionState.METADATA_KEY).orElse(null);
            if (rawOmission instanceof KnowledgeOmissionState omission) {
                KnowledgeOmissionState updated = omission;
                for (Long id : admittedIds) {
                    updated = updated.without(KnowledgeOmissionState.PROCESS, id);
                }
                if (!updated.isEmpty() || !omission.isEmpty()) {
                    update.put(KnowledgeOmissionState.STATE_KEY, updated.asStateMap());
                }
            }
        }
        if (anyBlocked) {
            List<ToolResponseMessage.ToolResponse> responses = new ArrayList<>();
            for (AssistantMessage.ToolCall call : allCalls) {
                ProcessGuardResult result = results.get(call.id());
                String content;
                if (result != null && !result.allowed()) {
                    content = result.toToolResponseJson();
                } else {
                    content = ProcessGuardResult.notExecutedInBatchJson();
                }
                responses.add(new ToolResponseMessage.ToolResponse(call.id(), call.name(), content));
            }
            update.put("messages", List.of(ToolResponseMessage.builder().responses(responses).build()));
        }
        return CompletableFuture.completedFuture(update);
    }

    /** 权限校验（90）之后、HITL（0）之前；同位置按注册顺序执行。 */
    @Override
    public int getOrder() {
        return 80;
    }

    @Override
    public String getName() {
        return "process_knowledge_guard";
    }

    @SuppressWarnings("unchecked")
    private List<AssistantMessage.ToolCall> findToolCalls(OverAllState state) {
        Object raw = state.value("messages").orElse(null);
        if (!(raw instanceof List<?> messages) || messages.isEmpty()
                || !(messages.getLast() instanceof AssistantMessage assistant)) {
            return List.of();
        }
        return assistant.getToolCalls() == null ? List.of() : assistant.getToolCalls();
    }

    @SuppressWarnings("unchecked")
    private Map<String, Object> parseArguments(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            var root = mapper.readTree(raw);
            var node = root != null && root.isObject() && root.path("request").isObject()
                    ? root.path("request") : root;
            if (node == null || !node.isObject()) {
                return Map.of();
            }
            return mapper.convertValue(node, Map.class);
        } catch (Exception error) {
            log.warn("流程门禁参数解析失败 errorType={}", error.getClass().getSimpleName());
            return Map.of();
        }
    }

    private void recordTrace(RunnableConfig config, AssistantMessage.ToolCall call, ProcessGuardResult result,
                             ProcessKnowledgeRuntime runtime) {
        if (traceMapper == null || result == null) {
            return;
        }
        try {
            AgentToolContext identity = config == null ? null
                    : (AgentToolContext) config.metadata(AgentToolContext.TRUSTED_CONTEXT).orElse(null);
            String runId = config == null ? "unknown"
                    : config.metadata("runId").map(String::valueOf).orElse("unknown");
            long userId = identity == null ? 0L : identity.userId();
            long conversationId = identity == null ? 0L : identity.conversationId();
            Map<String, Object> trace = new LinkedHashMap<>();
            trace.put("trigger", "write_tool");
            trace.put("toolName", call.name());
            trace.put("processCode", result.processCode());
            trace.put("operationCode", result.operationCode());
            trace.put("allowed", result.allowed());
            trace.put("status", result.status());
            trace.put("executed", false);
            trace.put("executedByGuard", false);
            trace.put("temporaryProvided", result.temporaryProvided());
            trace.put("admittedIds", result.admittedRules().stream()
                    .map(com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge::id).toList());
            trace.put("contentTokens", TokenEstimator.estimate(result.content()));
            trace.put("warnings", result.warnings());
            new AiAgentTraceRecorder(traceMapper, mapper,
                    new AiAgentTraceRecorder.Scope(userId, conversationId, runId, runtime.agentType()))
                    .record("PROCESS_GUARD", trace);
        } catch (RuntimeException error) {
            log.warn("流程门禁轨迹记录失败 errorType={}", error.getClass().getSimpleName());
        }
    }
}
