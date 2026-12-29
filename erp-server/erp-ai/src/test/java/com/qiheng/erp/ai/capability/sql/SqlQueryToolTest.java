package com.qiheng.erp.ai.capability.sql;

import com.qiheng.erp.ai.capability.knowledge.metric.MetricKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.capability.sql.SqlQueryTool;
import com.qiheng.erp.ai.shared.context.AgentToolContext;

import com.qiheng.erp.ai.capability.sql.SqlGraphService;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.method.MethodToolCallbackProvider;

import java.util.Map;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

/** 使用框架回调验证工具协议和可信上下文注入。 */
class SqlQueryToolTest {
    @Test
    void callbackUsesTrustedContextAcrossThreadsAndKeepsIdentityOutOfSchema() throws Exception {
        SqlGraphService service = mock(SqlGraphService.class);
        when(service.startForUser(eq(15L), eq(1001L), anyString(), anyMap()))
                .thenReturn(Map.of("sqlRunId", "run1", "status", "NEED_INFO", "message", "哪个仓库？"));
        var callback = MethodToolCallbackProvider.builder().toolObjects(new SqlQueryTool(service)).build().getToolCallbacks()[0];
        assertThat(callback.getToolDefinition().inputSchema()).doesNotContain("userId", "conversationId", "toolContext", "sqlRunId");
        assertThat(callback.getToolDefinition().inputSchema()).contains("goal", "dataRequirement", "grain", "expectedFields", "purpose", "FULL", "LIMITED");
        var schema = new ObjectMapper().readTree(callback.getToolDefinition().inputSchema());
        var requirement = schema.path("properties").path("requirement");
        assertThat(requirement.path("properties").path("expectedFields").path("type").asText()).isEqualTo("array");
        assertThat(requirement.path("properties").path("goal").path("description").asText()).contains("查询目标");
        assertThat(requirement.path("properties").path("dataRequirement").path("description").asText()).contains("FULL", "LIMITED");
        assertThat(requirement.path("required").toString()).contains("goal", "dataRequirement").doesNotContain("grain", "purpose");
        ToolContext context = new ToolContext(Map.of(AgentToolContext.CONTEXT_KEY, new AgentToolContext(15, 1001)));
        try (var executor = Executors.newSingleThreadExecutor()) {
            String result = executor.submit(() -> callback.call("{\"requirement\":{\"goal\":\"库存\",\"dataRequirement\":\"FULL\"}}", context)).get();
            assertThat(result).contains("NEED_INFO", "run1");
        }
        verify(service).startForUser(eq(15L), eq(1001L), anyString(), anyMap());
    }

    @Test
    void partialResultIsDeliveredAndAcknowledged() throws Exception {
        SqlGraphService service = mock(SqlGraphService.class);
        when(service.startForUser(eq(15L), eq(1001L), anyString(), anyMap()))
                .thenReturn(Map.of("sqlRunId", "run1", "status", "PARTIAL", "truncated", true));
        var callback = MethodToolCallbackProvider.builder().toolObjects(new SqlQueryTool(service)).build().getToolCallbacks()[0];
        ToolContext context = new ToolContext(Map.of(AgentToolContext.CONTEXT_KEY, new AgentToolContext(15, 1001)));
        String result = callback.call("{\"requirement\":{\"goal\":\"库存\",\"dataRequirement\":\"FULL\"}}", context);
        assertThat(result).contains("PARTIAL", "truncated");
        verify(service).startForUser(eq(15L), eq(1001L), anyString(), anyMap());
    }

    @Test
    void forwardsTrustedMetricRuntimeToSqlGraphWithSqlTemplate() throws Exception {
        SqlGraphService service = mock(SqlGraphService.class);
        MetricDefinition definition = new MetricDefinition(1005L, "库存金额", "定义", "公式",
                java.util.List.of(), java.util.List.of(), "元", "warehouse", 1, 1);
        var runtime = new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_MAIN,
                java.util.Map.of(1005L, definition), null, 12000);
        when(service.startForUserAtDate(eq(15L), eq(1001L), anyString(), anyMap(),
                eq("2026-12-28"), any(MetricKnowledgeRuntime.class)))
                .thenReturn(Map.of("sqlRunId", "run1", "status", "NEED_INFO"));
        when(service.startForUserAtDate(eq(15L), eq(1001L), anyString(), anyMap(), eq("2026-12-28")))
                .thenReturn(Map.of("sqlRunId", "run2", "status", "NEED_INFO"));
        var callback = MethodToolCallbackProvider.builder().toolObjects(new SqlQueryTool(service))
                .build().getToolCallbacks()[0];
        java.util.Map<String, Object> context = new java.util.HashMap<>();
        context.put(AgentToolContext.CONTEXT_KEY, new AgentToolContext(15, 1001, "2026-12-28"));
        context.put(MetricKnowledgeRuntime.METADATA_KEY, runtime);
        String result = callback.call(
                "{\"requirement\":{\"goal\":\"库存\",\"dataRequirement\":\"FULL\"}}",
                new ToolContext(context));
        assertThat(result).contains("NEED_INFO", "run1");
        org.mockito.ArgumentCaptor<MetricKnowledgeRuntime> captor =
                org.mockito.ArgumentCaptor.forClass(MetricKnowledgeRuntime.class);
        verify(service).startForUserAtDate(eq(15L), eq(1001L), anyString(), anyMap(),
                eq("2026-12-28"), captor.capture());
        assertThat(captor.getValue().agentType()).isEqualTo(MetricKnowledgeRuntime.AGENT_SQL);
        assertThat(captor.getValue().definitions()).containsKey(1005L);

        // 非可信 runtime 对象不进入 SQL 子图，回落到原有日期入口
        java.util.Map<String, Object> forged = new java.util.HashMap<>();
        forged.put(AgentToolContext.CONTEXT_KEY, new AgentToolContext(15, 1001, "2026-12-28"));
        forged.put(MetricKnowledgeRuntime.METADATA_KEY, "forged");
        String fallback = callback.call(
                "{\"requirement\":{\"goal\":\"库存\",\"dataRequirement\":\"FULL\"}}",
                new ToolContext(forged));
        assertThat(fallback).contains("NEED_INFO", "run2");
        verify(service).startForUserAtDate(eq(15L), eq(1001L), anyString(), anyMap(), eq("2026-12-28"));
    }

    @Test
    void rejectsMissingContextAndInvalidInputs() {
        SqlGraphService service = mock(SqlGraphService.class);
        var callback = MethodToolCallbackProvider.builder().toolObjects(new SqlQueryTool(service)).build().getToolCallbacks()[0];
        assertThatThrownBy(() -> callback.call("{\"requirement\":{\"goal\":\"库存\",\"dataRequirement\":\"FULL\"},\"userId\":15}", new ToolContext(Map.of("userId", 15L))))
                .hasRootCauseMessage("缺少可信 SQL 工具上下文");
        ToolContext context = new ToolContext(Map.of(AgentToolContext.CONTEXT_KEY, new AgentToolContext(15, 1001)));
        assertThatThrownBy(() -> callback.call("{}", context)).hasRootCauseMessage("请提供取数需求");
        verifyNoInteractions(service);
    }
}
