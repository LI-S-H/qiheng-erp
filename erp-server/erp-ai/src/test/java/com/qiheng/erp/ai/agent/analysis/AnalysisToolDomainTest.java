package com.qiheng.erp.ai.agent.analysis;

import com.alibaba.cloud.ai.graph.agent.tools.ToolContextConstants;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeBlock;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeRuntime;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;

import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AnalysisToolDomainTest {

    @Test
    void analysisSubgraphDomainChangesPropagateToMainStateUpdate() {
        AnalysisAgentService service = mock(AnalysisAgentService.class);
        DomainKnowledgeBlock oldBlock = new DomainKnowledgeBlock(1, 10, 1, null, "旧知识", "文档 > 旧知识",
                "旧正文", "h1", 3, 1, true);
        DomainKnowledgeBlock newBlock = new DomainKnowledgeBlock(2, 10, 1, null, "子图新增", "文档 > 子图新增",
                "子图新增正文", "h2", 5, 2, true);
        var mainRuntime = new DomainKnowledgeRuntime(DomainKnowledgeRuntime.AGENT_MAIN, Map.of(1L, oldBlock),
                17000, 2000, List.of(), true, Set.of(), Set.of(), Set.of());
        when(service.analyzeForMainAgent(any())).thenAnswer(invocation -> {
            AnalysisCommand command = invocation.getArgument(0);
            assertThat(command.domainKnowledge()).isNotNull();
            assertThat(command.domainKnowledge().agentType()).isEqualTo(DomainKnowledgeRuntime.AGENT_ANALYSIS);
            // 模拟分析子图工具经共享运行时更新知识块
            Map<Long, DomainKnowledgeBlock> updated = new LinkedHashMap<>();
            updated.put(2L, newBlock);
            updated.put(1L, oldBlock);
            command.domainKnowledge().replaceBlocks(updated);
            return new AnalysisResult("COMPLETED", "t", "ok", List.of(), List.of(), List.of(), null);
        });
        Map<String, Object> stateUpdate = new HashMap<>();
        Map<String, Object> context = new HashMap<>();
        context.put(AgentToolContext.CONTEXT_KEY, new AgentToolContext(7L, 9L, "2026-12-29"));
        context.put(DomainKnowledgeRuntime.METADATA_KEY, mainRuntime);
        context.put(ToolContextConstants.AGENT_STATE_FOR_UPDATE_CONTEXT_KEY, stateUpdate);
        AnalysisResult result = new AnalysisTool(service).analyzeData("分析库存", null, new ToolContext(context));
        assertThat(result.completion()).isEqualTo("COMPLETED");
        assertThat(mainRuntime.blocks().keySet()).containsExactly(2L, 1L);
        assertThat(stateUpdate).containsKey(DomainKnowledgeRuntime.STATE_KEY);
        @SuppressWarnings("unchecked")
        Map<Long, DomainKnowledgeBlock> persisted = (Map<Long, DomainKnowledgeBlock>)
                stateUpdate.get(DomainKnowledgeRuntime.STATE_KEY);
        assertThat(persisted).containsOnlyKeys(1L, 2L);
        ArgumentCaptor<AnalysisCommand> captor = ArgumentCaptor.forClass(AnalysisCommand.class);
        verify(service).analyzeForMainAgent(captor.capture());
        assertThat(captor.getValue().domainKnowledge()).isNotNull();
    }
}
