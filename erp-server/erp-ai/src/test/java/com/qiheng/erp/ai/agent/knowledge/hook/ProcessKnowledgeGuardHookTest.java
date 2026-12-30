package com.qiheng.erp.ai.agent.knowledge.hook;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.guard.ProcessKnowledgeGuard;
import com.qiheng.erp.ai.agent.knowledge.guard.ProcessOperationRegistry;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProcessKnowledgeGuardHookTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AiProcessKnowledgeProperties PROPERTIES = new AiProcessKnowledgeProperties(true,
            "ai_process_knowledge", null, null, null, null, null,
            new AiProcessKnowledgeProperties.Context(10000, 2000, 6000), null);

    private static AiProcessKnowledge rule(long id, String type, String name, int version, String content) {
        return new AiProcessKnowledge().setId(id).setKnowledgeType(type)
                .setProcessCode("PURCHASE_ORDER").setOperationCode("OPERATION".equals(type) ? "CANCEL" : "")
                .setName(name).setAliases(List.of()).setDescription("说明").setContent(content)
                .setVersion(version).setStatus(1);
    }

    private static AssistantMessage assistant(List<AssistantMessage.ToolCall> calls) {
        return AssistantMessage.builder().content("").toolCalls(calls).build();
    }

    private static AssistantMessage.ToolCall call(String id, String name, String args) {
        return new AssistantMessage.ToolCall(id, "function", name, args);
    }

    private static OverAllState stateWith(AssistantMessage assistant) {
        return new OverAllState(Map.of("messages", List.of(assistant)));
    }

    private static RunnableConfig config(ProcessKnowledgeRuntime runtime) {
        return RunnableConfig.builder().threadId("guard-hook")
                .addMetadata(ProcessKnowledgeRuntime.METADATA_KEY, runtime)
                .addMetadata(AgentToolContext.TRUSTED_CONTEXT, new AgentToolContext(7L, 9L, "2026-12-30"))
                .addMetadata("runId", "run-1")
                .build();
    }

    @Test
    void blocksMissingRulesWithToolResponseUpdatesStateAndSkipsNonWriteTools() throws Exception {
        AiProcessKnowledgeMapper mapper = mock(AiProcessKnowledgeMapper.class);
        when(mapper.selectEnabledRules("PURCHASE_ORDER", "CANCEL")).thenReturn(List.of(
                rule(3001, "PROCESS", "采购订单流程", 1, "流程正文"),
                rule(3005, "OPERATION", "取消采购订单", 2, "仅草稿可取消")));
        var guard = new ProcessKnowledgeGuard(mapper, new ProcessOperationRegistry(null), PROPERTIES);
        var traceMapper = mock(AiAgentTraceMapper.class);
        var hook = new ProcessKnowledgeGuardHook(guard, MAPPER, traceMapper);
        var runtime = new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN, Map.of(), 10000, 2000,
                List.of(), true, java.util.Set.of(), java.util.Set.of(), List.of());

        var assistant = assistant(List.of(call("c1", "cancel_purchase_order", "{\"request\":{\"orderId\":\"1001\"}}")));
        Map<String, Object> update = hook.afterModel(stateWith(assistant), config(runtime)).join();

        assertThat(update).containsKey("messages");
        ToolResponseMessage response = (ToolResponseMessage) ((List<?>) update.get("messages")).getFirst();
        JsonNode json = MAPPER.readTree(response.getResponses().getFirst().responseData());
        assertThat(json.get("status").asText()).isEqualTo("NEED_PREREQUISITE_KNOWLEDGE");
        assertThat(json.get("executed").asBoolean()).isFalse();
        assertThat(json.get("content").asText()).contains("仅草稿可取消");
        assertThat(response.getResponses().getFirst().name()).isEqualTo("cancel_purchase_order");
        assertThat(((Map<?, ?>) update.get(ProcessKnowledgeRuntime.STATE_KEY)).size()).isEqualTo(2);
        verify(traceMapper).insert(eq(7L), eq(9L), eq("run-1"), eq("MAIN"), eq("PROCESS_GUARD"), anyString());

        // 规则已进入运行时 Map 后再次发起：放行，不写回 ToolResponse
        var second = hook.afterModel(stateWith(assistant), config(runtime)).join();
        assertThat(second).containsKeys(ProcessKnowledgeRuntime.STATE_KEY,
                ProcessKnowledgeRuntime.GUARD_TEMP_STATE_KEY).doesNotContainKey("messages");

        // 知识搜索等非写工具不参与门禁
        var search = assistant(List.of(call("c2", "search_process_knowledge", "{\"query\":\"采购订单\"}")));
        assertThat(hook.afterModel(stateWith(search), config(runtime)).join()).isEmpty();
    }

    @Test
    void degradedRuntimeDoesNotOverwriteHistoricalProcessContextState() throws Exception {
        AiProcessKnowledgeMapper mapper = mock(AiProcessKnowledgeMapper.class);
        when(mapper.selectEnabledRules("PURCHASE_ORDER", "CANCEL")).thenReturn(List.of(
                rule(3001, "PROCESS", "采购订单流程", 1, "流程正文"),
                rule(3005, "OPERATION", "取消采购订单", 2, "仅草稿可取消")));
        var guard = new ProcessKnowledgeGuard(mapper, new ProcessOperationRegistry(null), PROPERTIES);
        var hook = new ProcessKnowledgeGuardHook(guard, MAPPER, null);
        var degraded = new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN, Map.of(), 10000, 2000,
                List.of("暂时无法核实会话中的操作流程知识"), false, java.util.Set.of(), java.util.Set.of(),
                List.of());
        Map<Long, Object> oldContext = Map.of(3001L, new com.qiheng.erp.ai.capability.knowledge.process.model
                .ProcessKnowledge(3001L, "PROCESS", "PURCHASE_ORDER", "", "采购订单流程", List.of(), "说明",
                "旧正文", 1, 1));
        var state = new OverAllState(Map.of("messages", List.of(assistant(List.of(
                call("c1", "cancel_purchase_order", "{\"orderId\":\"1001\"}"))))));
        var omission = com.qiheng.erp.ai.agent.knowledge.context.KnowledgeOmissionState.empty()
                .withPrompted(com.qiheng.erp.ai.agent.knowledge.context.KnowledgeOmissionState.PROCESS, 3001L, 1);
        var cfg = RunnableConfig.builder(config(degraded))
                .addMetadata(com.qiheng.erp.ai.agent.knowledge.context.KnowledgeOmissionState.METADATA_KEY, omission)
                .build();
        Map<String, Object> update = hook.afterModel(state, cfg).join();
        assertThat(update).containsKey("messages")
                .doesNotContainKeys(ProcessKnowledgeRuntime.STATE_KEY, ProcessKnowledgeRuntime.GUARD_TEMP_STATE_KEY,
                        com.qiheng.erp.ai.agent.knowledge.context.KnowledgeOmissionState.STATE_KEY);
        assertThat(oldContext).containsKey(3001L);
    }

    @Test
    void budgetFullTempRecordSurvivesHookPrecheckAndConsumesAfterExecution() throws Exception {
        AiProcessKnowledgeMapper mapper = mock(AiProcessKnowledgeMapper.class);
        when(mapper.selectEnabledRules("PURCHASE_ORDER", "CANCEL")).thenReturn(List.of(
                rule(3001, "PROCESS", "采购订单流程", 1, "流程"),
                rule(3005, "OPERATION", "取消采购订单", 1, "规则".repeat(400))));
        var smallProperties = new AiProcessKnowledgeProperties(true, "ai_process_knowledge", null, null, null,
                null, null, new AiProcessKnowledgeProperties.Context(100, 0, 6000), null);
        var guard = new ProcessKnowledgeGuard(mapper, new ProcessOperationRegistry(null), smallProperties);
        var hook = new ProcessKnowledgeGuardHook(guard, MAPPER, null);
        var runtime = new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN, Map.of(), 100, 0,
                List.of(), true, java.util.Set.of(), java.util.Set.of(), List.of());
        var assistant = assistant(List.of(call("c1", "cancel_purchase_order", "{\"orderId\":\"1001\"}")));
        Map<String, Object> first = hook.afterModel(stateWith(assistant), config(runtime)).join();
        ToolResponseMessage response = (ToolResponseMessage) ((List<?>) first.get("messages")).getFirst();
        assertThat(MAPPER.readTree(response.getResponses().getFirst().responseData()).get("status").asText())
                .isEqualTo("NEED_PREREQUISITE_KNOWLEDGE");
        // 模型重试：门禁放行，临时凭证保留供人工确认最终执行校验
        Map<String, Object> second = hook.afterModel(stateWith(assistant), config(runtime)).join();
        assertThat(second).doesNotContainKey("messages");
        assertThat(runtime.guardTempStateMap()).isNotEmpty();
        // 人工确认阶段再次校验仍放行；执行成功后消费清理
        Map<String, Object> args = Map.of("orderId", "1001");
        assertThat(guard.check("cancel_purchase_order", args, runtime, "run-1").allowed()).isTrue();
        guard.consumeTemp(runtime, "cancel_purchase_order", args);
        assertThat(runtime.guardTempStateMap()).isEmpty();
    }

    @Test
    void batchCallsAreAllNotExecutedWhenAnyCallNeedsPrerequisiteKnowledge() throws Exception {
        AiProcessKnowledgeMapper mapper = mock(AiProcessKnowledgeMapper.class);
        when(mapper.selectEnabledRules("PURCHASE_ORDER", "CANCEL")).thenReturn(List.of(
                rule(3001, "PROCESS", "采购订单流程", 1, "流程正文"),
                rule(3005, "OPERATION", "取消采购订单", 2, "仅草稿可取消")));
        when(mapper.selectEnabledRules("SALES_ORDER", "CANCEL")).thenReturn(List.of(
                rule(4001, "PROCESS", "销售订单流程", 1, "流程正文").setProcessCode("SALES_ORDER"),
                rule(4005, "OPERATION", "取消销售订单", 1, "销售取消规则").setProcessCode("SALES_ORDER")));
        var guard = new ProcessKnowledgeGuard(mapper, new ProcessOperationRegistry(null), PROPERTIES);
        var hook = new ProcessKnowledgeGuardHook(guard, MAPPER, null);
        var runtime = new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN, Map.of(
                4001L, new com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge(4001L,
                        "PROCESS", "SALES_ORDER", "", "销售订单流程", List.of(), "说明", "流程正文", 1, 1),
                4005L, new com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge(4005L,
                        "OPERATION", "SALES_ORDER", "CANCEL", "取消销售订单", List.of(), "说明", "销售取消规则",
                        1, 1)), 10000, 2000, List.of(), true, java.util.Set.of(), java.util.Set.of(), List.of());

        var assistant = assistant(List.of(
                call("c1", "cancel_purchase_order", "{\"orderId\":\"1001\"}"),
                call("c2", "cancel_sales_order", "{\"orderId\":\"2002\"}")));
        Map<String, Object> update = hook.afterModel(stateWith(assistant), config(runtime)).join();

        ToolResponseMessage response = (ToolResponseMessage) ((List<?>) update.get("messages")).getFirst();
        assertThat(response.getResponses()).hasSize(2);
        assertThat(MAPPER.readTree(response.getResponses().get(0).responseData()).get("status").asText())
                .isEqualTo("NEED_PREREQUISITE_KNOWLEDGE");
        assertThat(MAPPER.readTree(response.getResponses().get(1).responseData()).get("status").asText())
                .isEqualTo("NOT_EXECUTED");
        assertThat(runtime.contextMap()).containsOnlyKeys(3001L, 3005L, 4001L, 4005L);
    }
}
