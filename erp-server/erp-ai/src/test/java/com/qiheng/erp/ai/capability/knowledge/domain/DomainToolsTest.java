package com.qiheng.erp.ai.capability.knowledge.domain;





import com.qiheng.erp.ai.agent.knowledge.tool.DomainToolFormatter;
import com.qiheng.erp.ai.agent.knowledge.tool.ReadDomainKnowledgeTool;
import com.qiheng.erp.ai.agent.knowledge.tool.SearchDomainKnowledgeTool;
import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextConstants;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.search.domain.KnowledgeTextUtils;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.model.ToolContext;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DomainToolsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AiDomainKnowledgeProperties properties(int toolMaxTokens) {
        return new AiDomainKnowledgeProperties(true, "ai_domain_knowledge",
                new AiDomainKnowledgeProperties.Embedding("qwen3-embedding:0.6b", 1024, 8,
                        "http://127.0.0.1:11434", 5000),
                new AiDomainKnowledgeProperties.Chunking("domain-v1", 2000, 512, 64, 2),
                new AiDomainKnowledgeProperties.Query(2, 1500, 512),
                new AiDomainKnowledgeProperties.Retrieval(15, 100, 5000),
                new AiDomainKnowledgeProperties.Fusion(5, 0.2, 0.3, 0.2, 0.3, 0.4, 0.60),
                new AiDomainKnowledgeProperties.Llm("qwen3.5:2b-erp-10k", 10240, false, 0,
                        "http://127.0.0.1:11434", 5000, 1024),
                new AiDomainKnowledgeProperties.Rerank(15, 8500, 1024, 716, 1),
                new AiDomainKnowledgeProperties.Parent(0.70, 400),
                new AiDomainKnowledgeProperties.Context(17000, 2000, toolMaxTokens),
                new AiDomainKnowledgeProperties.Sync(300));
    }

    private DomainKnowledgeBlock block(long id, String content) {
        return new DomainKnowledgeBlock(id, 10, 2, null, "标题" + id, "文档 > 标题" + id, content,
                KnowledgeTextUtils.sha256(content), 50, id > 300 ? 2 : 1, true);
    }

    private Map<Long, DomainKnowledgeBlock> mapOf(List<DomainKnowledgeBlock> blocks) {
        Map<Long, DomainKnowledgeBlock> map = new LinkedHashMap<>();
        blocks.forEach(item -> map.put(item.id(), item));
        return map;
    }

    private ToolContext toolContext(DomainKnowledgeRuntime runtime, Map<String, Object> stateUpdate) {
        Map<String, Object> context = new HashMap<>();
        context.put(AgentToolContext.CONTEXT_KEY, new AgentToolContext(7L, 9L, "2026-12-29"));
        context.put(AgentToolContext.CURRENT_RUN_ID, "run-1");
        if (runtime != null) {
            context.put(DomainKnowledgeRuntime.METADATA_KEY, runtime);
        }
        if (stateUpdate != null) {
            context.put(ToolContextConstants.AGENT_STATE_FOR_UPDATE_CONTEXT_KEY, stateUpdate);
        }
        return new ToolContext(context);
    }

    @Test
    void searchToolOnlyReturnsNewBlocksWithoutWritingState() throws Exception {
        DomainKnowledgeService service = mock(DomainKnowledgeService.class);
        AiAgentTraceMapper traceMapper = mock(AiAgentTraceMapper.class);
        DomainKnowledgeBlock oldBlock = block(201, "历史知识正文");
        DomainKnowledgeBlock newBlock = block(301, "新检索知识正文");
        var runtime = new DomainKnowledgeRuntime("MAIN", mapOf(List.of(oldBlock)), 17000, 2000,
                List.of(), true, Set.of(), Set.of(), Set.of());
        var trace = new DomainTurnTrace("tool",
                DomainQueryDecision.retrieve("改写", false, null, "m", 1),
                new DomainRetrievalTrace("tool", "库存积压", "改写", true, false, null, 0, 0, List.of(),
                        List.of(), List.of(), 0.6, List.of(), List.of(301L), List.of(), "m", false, false,
                        false, List.of(), 1, 2, 3),
                List.of(301L), List.of(), List.of(), Map.of(), List.of(), 0, 0, List.of(), 5);
        when(service.searchForToolByRefs(eq("库存积压原因"), any())).thenReturn(new DomainToolOutcome(
                List.of(newBlock), trace, List.of(), null, null,
                false));
        var tool = new SearchDomainKnowledgeTool(service, properties(6000), MAPPER, traceMapper);
        Map<String, Object> stateUpdate = new LinkedHashMap<>();
        String payload = tool.search("库存积压原因", toolContext(runtime, stateUpdate));
        assertThat(stateUpdate).doesNotContainKey(DomainKnowledgeRuntime.STATE_KEY);
        assertThat(runtime.blocks()).containsOnlyKeys(201L);
        assertThat(runtime.toolShownIds()).containsExactly(301L);
        assertThat(runtime.rendered().text()).contains("历史知识正文");
        JsonNode json = MAPPER.readTree(payload);
        assertThat(json.get("status").asText()).isEqualTo("OK");
        assertThat(json.get("blocks")).hasSize(1);
        assertThat(json.get("blocks").get(0).get("id").asInt()).isEqualTo(301);
        assertThat(json.get("blocks").get(0).get("documentVersion").asInt()).isEqualTo(2);
        assertThat(json.get("blocks").get(0).get("sectionPath").asText()).contains("标题301");
        assertThat(json.get("blocks").get(0).get("content").asText()).isEqualTo("新检索知识正文");
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(traceMapper).insert(eq(7L), eq(9L), eq("run-1"), eq("MAIN"), eq("DOMAIN_RETRIEVAL"),
                content.capture());
        assertThat(content.getValue()).contains("\"trigger\":\"tool\"").contains("301");
    }

    @Test
    void searchToolRejectsBlankQueryAndRespectsToolBudgetWithOmittedHint() throws Exception {
        DomainKnowledgeService service = mock(DomainKnowledgeService.class);
        DomainKnowledgeBlock large = new DomainKnowledgeBlock(301, 10, 1, null, "大块", "文档 > 大块",
                "很长的正文内容".repeat(80), KnowledgeTextUtils.sha256("很长的正文内容".repeat(80)), 560, 1, true);
        var outcome = new DomainToolOutcome(List.of(large),
                new DomainTurnTrace("tool", null, null, List.of(301L), List.of(), List.of(), Map.of(), List.of(),
                        0, 0, List.of(), 1), List.of(), null, null, false);
        when(service.searchForToolByRefs(anyString(), any())).thenReturn(outcome);
        var runtime = new DomainKnowledgeRuntime("MAIN", mapOf(List.of(block(201, "旧知识"))), 17000);
        var tool = new SearchDomainKnowledgeTool(service, properties(120), MAPPER, null);
        JsonNode blank = MAPPER.readTree(tool.search("   ", toolContext(runtime, new LinkedHashMap<>())));
        assertThat(blank.get("status").asText()).isEqualTo("ERROR");
        verify(service, never()).searchForTool(anyString(), any());
        String limitedRaw = tool.search("大块知识", toolContext(runtime, new LinkedHashMap<>()));
        JsonNode limited = MAPPER.readTree(limitedRaw);
        assertThat(limited.get("blocks")).isEmpty();
        assertThat(limited.get("omitted").get(0).get("id").asInt()).isEqualTo(301);
        assertThat(limited.get("omittedCount").asInt()).isEqualTo(1);
        assertThat(limited.get("omittedHint").asText()).contains("read_domain_knowledge");
        assertThat(com.qiheng.erp.ai.shared.text.TokenEstimator.estimate(limitedRaw)).isLessThanOrEqualTo(120);
    }

    @Test
    void readToolReadsOnlySessionBlocksAndDoesNotSearchOrExposeInvalid() throws Exception {
        DomainKnowledgeService service = mock(DomainKnowledgeService.class);
        AiAgentTraceMapper traceMapper = mock(AiAgentTraceMapper.class);
        DomainKnowledgeBlock b301 = block(301, "补读正文");
        var runtime = new DomainKnowledgeRuntime("MAIN", mapOf(List.of(b301, block(201, "系统正文"))), 17000);
        when(service.readBlocks(eq(List.of(301L, 999L)), any(), any(), any())).thenReturn(
                new DomainReadResult(List.of(b301), List.of(999L), null));
        var tool = new ReadDomainKnowledgeTool(service, properties(6000), MAPPER, traceMapper);
        String payload = tool.read(List.of(301L, 999L), toolContext(runtime, new LinkedHashMap<>()));
        JsonNode json = MAPPER.readTree(payload);
        assertThat(json.get("status").asText()).isEqualTo("PARTIAL");
        assertThat(json.get("blocks").get(0).get("id").asInt()).isEqualTo(301);
        assertThat(json.get("blocks").get(0).get("content").asText()).isEqualTo("补读正文");
        assertThat(json.get("invalidIds").get(0).asInt()).isEqualTo(999);
        assertThat(runtime.toolShownIds()).containsExactly(301L);
        assertThat(runtime.rendered().text()).doesNotContain("补读正文").contains("系统正文");
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(traceMapper).insert(eq(7L), eq(9L), eq("run-1"), eq("MAIN"), eq("DOMAIN_RETRIEVAL"),
                content.capture());
        assertThat(content.getValue()).contains("read_tool", "999");
        JsonNode tooMany = MAPPER.readTree(tool.read(List.of(1L, 2L, 3L, 4L, 5L, 6L),
                toolContext(runtime, new LinkedHashMap<>())));
        assertThat(tooMany.get("status").asText()).isEqualTo("ERROR");
        assertThatThrownBy(() -> tool.read(List.of(301L), new ToolContext(new HashMap<>())))
                .isInstanceOf(IllegalStateException.class);
    }

    @Test
    void omittedIdentifiersDoNotConsumeBodyAllowance() {
        List<DomainKnowledgeBlock> many = new ArrayList<>();
        many.add(block(101L, "应该显示的正文"));
        for (long i = 102; i <= 115; i++) {
            many.add(block(i, "长文".repeat(500)));
        }
        var result = DomainToolFormatter.formatRead(new DomainReadResult(many, List.of(), null), 180);
        assertThat(result.displayedIds()).containsExactly(101L);
        assertThat(result.omittedIds()).hasSize(14);
        assertThat(result.payload()).contains("应该显示的正文");
    }
}
