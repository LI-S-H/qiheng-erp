package com.qiheng.erp.ai.agent.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.runtime.interceptor.ToolJsonInterceptor;
import com.qiheng.erp.ai.capability.dataset.DatasetManager;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeBlock;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeRuntime;
import com.qiheng.erp.ai.capability.python.AnalysisResultStore;
import com.qiheng.erp.ai.capability.python.AnalysisResultTool;
import com.qiheng.erp.ai.capability.python.PythonAnalysisTool;
import com.qiheng.erp.ai.capability.python.PythonSandboxRuntime;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AnalysisDomainKnowledgeTest {

    @Test
    void analysisModelReceivesDomainTemplateAndRecordsInjectionTrace() throws Exception {
        var model = mock(ChatModel.class);
        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        when(model.call(captor.capture())).thenReturn(new ChatResponse(List.of(
                new Generation(new AssistantMessage("{\"completion\":\"COMPLETED\",\"summary\":\"完成\"}")))));
        var mapper = new ObjectMapper();
        var datasetManager = mock(DatasetManager.class);
        when(datasetManager.listReady(7L, 9L)).thenReturn(List.of());
        var resultStore = mock(AnalysisResultStore.class);
        when(resultStore.list(any(), anyString())).thenReturn(List.of());
        var traceMapper = mock(AiAgentTraceMapper.class);
        var service = new AnalysisAgentService(model, mock(PythonAnalysisTool.class),
                mock(PythonSandboxRuntime.class), "分析提示", traceMapper, mapper, null, null,
                new ToolJsonInterceptor(mapper), null, mock(AnalysisResultTool.class), datasetManager,
                resultStore, null, null, null);
        DomainKnowledgeBlock block = new DomainKnowledgeBlock(301, 10, 2, null, "库存积压",
                "文档 > 库存积压", "领域知识分析正文内容", "hash", 20, 1, true);
        var runtime = new DomainKnowledgeRuntime(DomainKnowledgeRuntime.AGENT_MAIN, Map.of(301L, block),
                17000, 2000, List.of(), true, Set.of(), Set.of(), Set.of());
        var result = service.analyzeForMainAgent(new AnalysisCommand("分析库存积压", null,
                new AgentToolContext(7L, 9L, "2026-12-29"), null, null, runtime));
        assertThat(result.completion()).isEqualTo("COMPLETED");
        Prompt prompt = captor.getValue();
        String system = prompt.getSystemMessage() == null ? "" : prompt.getSystemMessage().getText();
        assertThat(system).contains("分析提示", "【领域知识使用说明】", "领域知识分析正文内容", "文档 > 库存积压");
        assertThat(prompt.getInstructions().stream().filter(org.springframework.ai.chat.messages.UserMessage.class::isInstance)
                .map(org.springframework.ai.chat.messages.Message::getText)
                .reduce("", (left, right) -> left + "\n" + right)).doesNotContain("领域知识分析正文内容");
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(traceMapper).insert(org.mockito.ArgumentMatchers.eq(7L), org.mockito.ArgumentMatchers.eq(9L),
                anyString(), org.mockito.ArgumentMatchers.eq("ANALYSIS"),
                org.mockito.ArgumentMatchers.eq("DOMAIN_INJECTION"), content.capture());
        assertThat(content.getValue()).contains("renderedIds", "301");
    }
}
