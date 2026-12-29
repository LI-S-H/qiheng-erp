package com.qiheng.erp.ai.agent.analysis;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.runtime.interceptor.ToolJsonInterceptor;
import com.qiheng.erp.ai.capability.dataset.DatasetManager;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricKnowledgeRenderer;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDependency;
import com.qiheng.erp.ai.capability.python.AnalysisResultStore;
import com.qiheng.erp.ai.capability.python.AnalysisResultTool;
import com.qiheng.erp.ai.capability.python.PythonAnalysisTool;
import com.qiheng.erp.ai.capability.python.PythonSandboxRuntime;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 验证分析智能体实际接收的是 ANALYSIS 指标模板，且知识区不进入交互消息。 */
class AnalysisMetricKnowledgeTest {

    @Test
    void analysisModelReceivesAnalysisTemplateFromTrustedContext() throws Exception {
        var model = mock(ChatModel.class);
        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        when(model.call(captor.capture())).thenReturn(new ChatResponse(List.of(
                new Generation(new AssistantMessage("{\"completion\":\"COMPLETED\",\"summary\":\"完成\"}")))));
        var mapper = new ObjectMapper();
        var datasetManager = mock(DatasetManager.class);
        when(datasetManager.listReady(7L, 9L)).thenReturn(List.of());
        var resultStore = mock(AnalysisResultStore.class);
        when(resultStore.list(any(), anyString())).thenReturn(List.of());
        var service = new AnalysisAgentService(model, mock(PythonAnalysisTool.class),
                mock(PythonSandboxRuntime.class), "基础分析提示", mock(AiAgentTraceMapper.class), mapper,
                null, null, new ToolJsonInterceptor(mapper), null, mock(AnalysisResultTool.class),
                datasetManager, resultStore, null, null, null);
        MetricDefinition definition = new MetricDefinition(1005L, "库存金额", "库存资金占用金额", "库存数量 × 参考采购价",
                List.of(new MetricDependency("库存与价格", List.of("warehouse_stock", "product"),
                        "stock_qty × reference_purchase_price / 10000")),
                List.of("参考价为空标未知"), "元", "warehouse", 1, 1);
        AuthorizedSchemaSnapshot snapshot = AuthorizedSchemaSnapshot.of("", List.of(
                        new AuthorizedSchemaSnapshot.Table("warehouse_stock", "库存余额", "warehouse", false, null),
                        new AuthorizedSchemaSnapshot.Table("product", "商品", "product", false, null)),
                Map.of("warehouse_stock", List.of(new AuthorizedSchemaSnapshot.Column("stock_qty", false, false)),
                        "product", List.of(new AuthorizedSchemaSnapshot.Column("reference_purchase_price", true, false))));
        var runtime = new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_ANALYSIS,
                Map.of(1005L, definition), snapshot, 12000, List.of());

        var result = service.analyzeForMainAgent(new AnalysisCommand("分析库存金额", null,
                new AgentToolContext(7L, 9L, "2026-12-28"), null, runtime));

        assertThat(result.completion()).isEqualTo("COMPLETED");
        Prompt prompt = captor.getValue();
        String system = prompt.getSystemMessage() == null ? "" : prompt.getSystemMessage().getText();
        assertThat(system).contains("基础分析提示", "以下为企业标准指标口径", "库存金额", "单位：元",
                "公式：库存数量 × 参考采购价", "参考价为空标未知", "1) 库存与价格", "stock_qty × reference_purchase_price / 10000");
        String conversation = prompt.getInstructions().stream()
                .filter(org.springframework.ai.chat.messages.UserMessage.class::isInstance)
                .map(org.springframework.ai.chat.messages.Message::getText)
                .reduce("", (left, right) -> left + "\n" + right);
        assertThat(conversation).doesNotContain(MetricKnowledgeRenderer.MARKER, "库存数量 × 参考采购价");
        verify(model).call(any(Prompt.class));
    }
}
