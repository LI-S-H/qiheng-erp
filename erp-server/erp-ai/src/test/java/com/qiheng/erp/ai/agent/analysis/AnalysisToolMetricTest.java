package com.qiheng.erp.ai.agent.analysis;

import com.qiheng.erp.ai.capability.knowledge.metric.MetricKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.model.ToolContext;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AnalysisToolMetricTest {

    @Test
    void passesTrustedMetricRuntimeFromToolContextToAnalysisCommand() {
        AnalysisAgentService service = mock(AnalysisAgentService.class);
        when(service.analyzeForMainAgent(any())).thenReturn(new AnalysisResult("COMPLETED", "t", "ok",
                List.of(), List.of(), List.of(), null));
        MetricDefinition definition = new MetricDefinition(1005L, "库存金额", "定义", "公式",
                List.of(), List.of(), "元", "warehouse", 1, 1);
        var runtime = new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_MAIN,
                Map.of(1005L, definition), null, 12000);
        var context = new HashMap<String, Object>();
        context.put(AgentToolContext.CONTEXT_KEY, new AgentToolContext(7L, 9L, "2026-12-28"));
        context.put(MetricKnowledgeRuntime.METADATA_KEY, runtime);
        var result = new AnalysisTool(service).analyzeData("分析库存金额", null, new ToolContext(context));
        assertThat(result.completion()).isEqualTo("COMPLETED");
        ArgumentCaptor<AnalysisCommand> captor = ArgumentCaptor.forClass(AnalysisCommand.class);
        verify(service).analyzeForMainAgent(captor.capture());
        AnalysisCommand command = captor.getValue();
        assertThat(command.metricKnowledge()).isNotNull();
        assertThat(command.metricKnowledge().agentType()).isEqualTo(MetricKnowledgeRuntime.AGENT_ANALYSIS);
        assertThat(command.metricKnowledge().definitions()).containsKey(1005L);
    }
}
