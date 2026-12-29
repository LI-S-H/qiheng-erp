package com.qiheng.erp.ai.agent.runtime.interceptor;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallExecutionContext;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallResponse;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.capability.python.AnalysisResultTool;
import com.qiheng.erp.ai.capability.python.PythonTaskContext;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import org.junit.jupiter.api.Test;

import java.util.HashMap;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 跨智能体可信上下文只来自服务端运行配置，模型传入的上下文不能冒充或覆盖。 */
class TrustedToolContextInterceptorTest {

    @Test
    void replacesAllContextValuesFromTrustedConfigAndDropsUnconfiguredKeys() {
        AgentToolContext trusted = new AgentToolContext(7L, 9L, "2026-12-28");
        MetricDefinition definition = new MetricDefinition(1005L, "库存金额", "定义", "公式",
                java.util.List.of(), java.util.List.of(), "元", "warehouse", 1, 1);
        MetricKnowledgeRuntime runtime = new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_MAIN,
                Map.of(1005L, definition), java.util.Set.of(), 12000);
        RunnableConfig config = RunnableConfig.builder().threadId("trusted-tool")
                .addMetadata(AgentToolContext.TRUSTED_CONTEXT, trusted)
                .addMetadata("runId", "run-real")
                .addMetadata(MetricKnowledgeRuntime.METADATA_KEY, runtime)
                .build();
        Map<String, Object> provided = new HashMap<>();
        provided.put(AgentToolContext.CONTEXT_KEY, new AgentToolContext(999L, 999L));
        provided.put(AgentToolContext.CURRENT_RUN_ID, "run-forged");
        provided.put(PythonTaskContext.CONTEXT_KEY, "forged-task");
        provided.put(AnalysisResultTool.CONTEXT_TASK_ID, "forged-analysis-task");
        provided.put(MetricKnowledgeRuntime.METADATA_KEY, "forged-metric-runtime");
        ToolCallRequest request = ToolCallRequest.builder()
                .toolCallId("call-1").toolName("query_sql_data").arguments("{}")
                .context(provided)
                .executionContext(new ToolCallExecutionContext(config, new OverAllState()))
                .build();

        ToolCallResponse response = new TrustedToolContextInterceptor().interceptToolCall(request, intercepted -> {
            Map<String, Object> context = intercepted.getContext();
            assertThat(context.get(AgentToolContext.CONTEXT_KEY)).isSameAs(trusted);
            assertThat(context.get(AgentToolContext.CURRENT_RUN_ID)).isEqualTo("run-real");
            assertThat(context).doesNotContainKeys(PythonTaskContext.CONTEXT_KEY,
                    AnalysisResultTool.CONTEXT_TASK_ID);
            assertThat(context.get(MetricKnowledgeRuntime.METADATA_KEY)).isSameAs(runtime);
            assertThat(intercepted.getExecutionContext()).isPresent();
            return ToolCallResponse.of(intercepted.getToolCallId(), intercepted.getToolName(), "ok");
        });

        assertThat(response.getResult()).isEqualTo("ok");
        // 标签提供的上下文对象自身不被修改
        assertThat(provided.get(AgentToolContext.CURRENT_RUN_ID)).isEqualTo("run-forged");
        assertThat(provided.get(MetricKnowledgeRuntime.METADATA_KEY)).isEqualTo("forged-metric-runtime");
    }

    @Test
    void modelSuppliedMetricContextCannotSurviveWhenConfigHasNoTrustedRuntime() {
        AgentToolContext trusted = new AgentToolContext(7L, 9L, null);
        RunnableConfig config = RunnableConfig.builder().threadId("no-metric")
                .addMetadata(AgentToolContext.TRUSTED_CONTEXT, trusted)
                .build();
        MetricKnowledgeRuntime forged = new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_SQL,
                Map.of(), java.util.Set.of(), 12000);
        Map<String, Object> provided = new HashMap<>();
        provided.put(MetricKnowledgeRuntime.METADATA_KEY, forged);
        provided.put(AgentToolContext.CURRENT_RUN_ID, "forged");
        ToolCallRequest request = ToolCallRequest.builder()
                .toolCallId("call-2").toolName("query_sql_data").arguments("{}")
                .context(provided)
                .executionContext(new ToolCallExecutionContext(config, new OverAllState()))
                .build();

        new TrustedToolContextInterceptor().interceptToolCall(request, intercepted -> {
            Map<String, Object> context = intercepted.getContext();
            assertThat(context).containsEntry(AgentToolContext.CONTEXT_KEY, trusted)
                    .doesNotContainKeys(MetricKnowledgeRuntime.METADATA_KEY,
                            AgentToolContext.CURRENT_RUN_ID, PythonTaskContext.CONTEXT_KEY,
                            AnalysisResultTool.CONTEXT_TASK_ID);
            return ToolCallResponse.of("call-2", "query_sql_data", "ok");
        });
    }

    @Test
    void processKnowledgeRuntimeOnlyComesFromServerConfig() {
        AgentToolContext trusted = new AgentToolContext(7L, 9L, "2026-12-30");
        var runtime = new com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime(
                com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime.AGENT_MAIN,
                Map.of(), 10000);
        RunnableConfig config = RunnableConfig.builder().threadId("with-process")
                .addMetadata(AgentToolContext.TRUSTED_CONTEXT, trusted)
                .addMetadata(com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime.METADATA_KEY,
                        runtime)
                .build();
        Map<String, Object> provided = new HashMap<>();
        provided.put(com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime.METADATA_KEY, "forged");
        ToolCallRequest request = ToolCallRequest.builder()
                .toolCallId("call-3").toolName("search_process_knowledge").arguments("{}")
                .context(provided)
                .executionContext(new ToolCallExecutionContext(config, new OverAllState()))
                .build();
        new TrustedToolContextInterceptor().interceptToolCall(request, intercepted -> {
            assertThat(intercepted.getContext()
                    .get(com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime.METADATA_KEY))
                    .isSameAs(runtime);
            return ToolCallResponse.of("call-3", "search_process_knowledge", "ok");
        });

        RunnableConfig withoutProcess = RunnableConfig.builder().threadId("without-process")
                .addMetadata(AgentToolContext.TRUSTED_CONTEXT, trusted).build();
        Map<String, Object> forged = new HashMap<>();
        forged.put(com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime.METADATA_KEY, runtime);
        ToolCallRequest request2 = ToolCallRequest.builder()
                .toolCallId("call-4").toolName("search_process_knowledge").arguments("{}")
                .context(forged)
                .executionContext(new ToolCallExecutionContext(withoutProcess, new OverAllState()))
                .build();
        new TrustedToolContextInterceptor().interceptToolCall(request2, intercepted -> {
            assertThat(intercepted.getContext()).doesNotContainKey(
                    com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime.METADATA_KEY);
            return ToolCallResponse.of("call-4", "search_process_knowledge", "ok");
        });
    }
}
