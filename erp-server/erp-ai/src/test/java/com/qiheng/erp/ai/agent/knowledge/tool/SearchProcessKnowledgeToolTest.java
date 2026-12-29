package com.qiheng.erp.ai.agent.knowledge.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessToolOutcome;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SearchProcessKnowledgeToolTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AiProcessKnowledgeProperties PROPERTIES = new AiProcessKnowledgeProperties(true,
            "ai_process_knowledge", null, null, null, null, null,
            new AiProcessKnowledgeProperties.Context(10000, 2000, 6000), null);

    private static ProcessKnowledge knowledge(long id, String name, String content, int version) {
        return new ProcessKnowledge(id, "PROCESS", "PURCHASE_ORDER", "", name, List.of(), "说明", content,
                version, 1);
    }

    private ToolContext context(ProcessKnowledgeRuntime runtime) {
        Map<String, Object> values = new HashMap<>();
        values.put(AgentToolContext.CONTEXT_KEY, new AgentToolContext(7L, 9L, "2026-12-30"));
        values.put(AgentToolContext.CURRENT_RUN_ID, "run-1");
        values.put(ProcessKnowledgeRuntime.METADATA_KEY, runtime);
        return new ToolContext(values);
    }

    @Test
    void returnsNewKnowledgeMarksVisibleVersionAndNeverWritesContextMap() throws Exception {
        ProcessKnowledgeService service = mock(ProcessKnowledgeService.class);
        var visible = new ArrayList<Map<Long, Integer>>();
        when(service.searchForTool(anyString(), any(), any(), any(), any())).thenAnswer(invocation -> {
            @SuppressWarnings("unchecked")
            Map<Long, Integer> current = (Map<Long, Integer>) invocation.getArgument(4);
            visible.add(Map.copyOf(current));
            if (current.containsKey(3002L) && current.get(3002L) == 1) {
                return new ProcessToolOutcome(List.of(), List.of(3002L), List.of(), null, List.of());
            }
            return new ProcessToolOutcome(List.of(knowledge(3002L, "取消采购订单", "仅草稿可取消。", 1)),
                    List.of(), List.of(), null, List.of());
        });
        var tool = new SearchProcessKnowledgeTool(service, PROPERTIES, MAPPER, null);
        var runtime = new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN,
                Map.of(3001L, knowledge(3001L, "采购订单流程", "流程正文", 1)), 10000, 2000, List.of(), true,
                Set.of(3001L), Set.of(), List.of());

        JsonNode first = MAPPER.readTree(tool.search("取消采购订单", null, null, null, context(runtime)));
        assertThat(first.get("status").asText()).isEqualTo("OK");
        assertThat(first.get("content").asText()).contains("取消采购订单", "仅草稿可取消。");
        assertThat(first.has("id")).isFalse();
        assertThat(runtime.visibleVersions()).containsEntry(3001L, 1).containsEntry(3002L, 1);
        assertThat(runtime.contextMap()).containsOnlyKeys(3001L);
        assertThat(visible.getFirst()).containsEntry(3001L, 1);

        JsonNode second = MAPPER.readTree(tool.search("取消采购订单", null, null, null, context(runtime)));
        assertThat(second.get("status").asText()).isEqualTo("ALREADY_PRESENT");
        assertThat(second.get("message").asText()).isEqualTo("对应知识已在当前上下文或前文中存在，无需重复查看。");
        assertThat(second.has("content")).isFalse();

        // 工具消息压缩后可再次获取
        runtime.clearToolShown();
        JsonNode again = MAPPER.readTree(tool.search("取消采购订单", null, null, null, context(runtime)));
        assertThat(again.get("status").asText()).isEqualTo("OK");
        assertThat(visible.getLast()).doesNotContainKey(3002L);
    }

    @Test
    void supportsIdReadsAndUnifiedStatusesWithExactMessages() throws Exception {
        ProcessKnowledgeService service = mock(ProcessKnowledgeService.class);
        when(service.searchForTool(isNull(), eq(List.of(3005L)), isNull(), isNull(), any()))
                .thenReturn(new ProcessToolOutcome(List.of(), List.of(), List.of(3005L), null, List.of()));
        when(service.searchForTool(eq("不存在"), any(), any(), any(), any()))
                .thenReturn(new ProcessToolOutcome(List.of(), List.of(), List.of(), null, List.of()));
        when(service.searchForTool(eq("异常"), any(), any(), any(), any()))
                .thenReturn(ProcessToolOutcome.unavailable("down", "流程检索异常"));
        when(service.searchForTool(isNull(), any(), eq(List.of("采购订单")), isNull(), any()))
                .thenReturn(new ProcessToolOutcome(List.of(knowledge(3001L, "采购订单流程", "流程正文", 1)),
                        List.of(), List.of(), null, List.of()));
        var tool = new SearchProcessKnowledgeTool(service, PROPERTIES, MAPPER, null);
        var runtime = new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN, Map.of(), 10000, 2000,
                List.of(), true, Set.of(), Set.of(), List.of());

        JsonNode invalid = MAPPER.readTree(tool.search(null, null, null, List.of(3005L), context(runtime)));
        assertThat(invalid.get("status").asText()).isEqualTo("NO_HIT");
        assertThat(invalid.get("message").asText()).isEqualTo("当前搜索未搜寻到对应知识。");
        assertThat(invalid.at("/invalidIds/0").asLong()).isEqualTo(3005L);

        JsonNode noHit = MAPPER.readTree(tool.search("不存在", null, null, null, context(runtime)));
        assertThat(noHit.get("status").asText()).isEqualTo("NO_HIT");
        assertThat(noHit.get("message").asText()).isEqualTo("当前搜索未搜寻到对应知识。");

        JsonNode error = MAPPER.readTree(tool.search("异常", null, null, null, context(runtime)));
        assertThat(error.get("status").asText()).isEqualTo("ERROR");
        assertThat(error.get("message").asText()).isEqualTo("当前知识检索服务暂时不可用，请稍后重试。");
        assertThat(error.has("error")).isFalse();

        JsonNode namesOnly = MAPPER.readTree(tool.search(null, List.of("采购订单"), null, null, context(runtime)));
        assertThat(namesOnly.get("status").asText()).isEqualTo("OK");
        assertThat(namesOnly.get("content").asText()).contains("流程正文");
    }

    @Test
    void rejectsBlankParamsNonMainAgentAndEnforcesToolBodyBudget() throws Exception {
        ProcessKnowledgeService service = mock(ProcessKnowledgeService.class);
        when(service.searchForTool(anyString(), any(), any(), any(), any())).thenReturn(
                new ProcessToolOutcome(List.of(knowledge(1L, "短规则", "短正文", 1),
                        knowledge(2L, "超大规则", "规则".repeat(4000), 1)), List.of(), List.of(), null, List.of()));
        var tool = new SearchProcessKnowledgeTool(service, PROPERTIES, MAPPER, null);
        var main = new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN, Map.of(), 10000, 2000,
                List.of(), true, Set.of(), Set.of(), List.of());
        JsonNode blank = MAPPER.readTree(tool.search(" ", null, null, null, context(main)));
        assertThat(blank.get("status").asText()).isEqualTo("ERROR");
        assertThat(blank.get("error").asText()).contains("不能同时为空");

        var analysis = new ProcessKnowledgeRuntime("ANALYSIS", Map.of(), 10000, 2000, List.of(), true, Set.of(),
                Set.of(), List.of());
        JsonNode rejected = MAPPER.readTree(tool.search("采购订单", null, null, null, context(analysis)));
        assertThat(rejected.get("status").asText()).isEqualTo("ERROR");

        JsonNode budget = MAPPER.readTree(tool.search("流程", null, null, null, context(main)));
        assertThat(budget.get("status").asText()).isEqualTo("OK");
        assertThat(budget.get("content").asText()).contains("短正文").doesNotContain("超大规则");
        assertThat(budget.at("/omittedIds/0").asLong()).isEqualTo(2L);
        assertThat(budget.get("omittedHint").asText()).contains("knowledgeIds");
        assertThat(main.visibleVersions()).containsKey(1L).doesNotContainKey(2L);
        verify(service).searchForTool(eq("流程"), any(), any(), any(), any());
    }

    @Test
    void processToolAndInterceptorAreNotReferencedByAnalysisOrReportAgents() throws Exception {
        String analysis = java.nio.file.Files.readString(
                java.nio.file.Path.of("src/main/java/com/qiheng/erp/ai/agent/analysis/AnalysisAgentService.java"));
        String report = java.nio.file.Files.readString(
                java.nio.file.Path.of("src/main/java/com/qiheng/erp/ai/agent/report/ReportAgents.java"));
        assertThat(analysis).doesNotContain("SearchProcessKnowledgeTool", "ProcessKnowledgeInterceptor",
                "ProcessKnowledgeRuntime");
        assertThat(report).doesNotContain("SearchProcessKnowledgeTool", "ProcessKnowledgeInterceptor",
                "ProcessKnowledgeRuntime");
    }
}
