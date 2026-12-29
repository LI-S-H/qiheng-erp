package com.qiheng.erp.ai.capability.knowledge.metric;




import com.qiheng.erp.ai.agent.knowledge.interceptor.MetricKnowledgeInterceptor;
import com.qiheng.erp.ai.agent.knowledge.renderer.MetricKnowledgeRenderer;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MetricKnowledgeInterceptorTest {

    @Test
    void appendsKnowledgeSectionToSystemMessageWithoutDuplicatingMessages() {
        MetricDefinition definition = new MetricDefinition(1002L, "可用库存", "账面减锁定", "账面 − 锁定",
                List.of(), List.of("按仓库和商品计算"), "件", "warehouse", 1, 1);
        MetricKnowledgeRuntime runtime = new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_MAIN,
                Map.of(1002L, definition), null, 12000);
        ModelRequest request = ModelRequest.builder()
                .systemMessage(new SystemMessage("基础提示"))
                .messages(List.of())
                .context(Map.of(MetricKnowledgeRuntime.METADATA_KEY, runtime))
                .build();
        MetricKnowledgeInterceptor interceptor = new MetricKnowledgeInterceptor("MAIN");
        ModelResponse response = interceptor.interceptModel(request, intercepted -> {
            assertThat(intercepted.getSystemMessage().getText())
                    .contains("基础提示", MetricKnowledgeRenderer.MARKER, "可用库存", "公式：账面 − 锁定");
            assertThat(intercepted.getMessages()).isEmpty();
            return new ModelResponse("ok");
        });
        assertThat(response).isNotNull();
    }

    @Test
    void keepsMessagesUnchangedAndDoesNotAppendKnowledgeTwice() {
        MetricDefinition definition = new MetricDefinition(1002L, "可用库存", "账面减锁定", "账面 − 锁定",
                List.of(), List.of("按仓库和商品计算"), "件", "warehouse", 1, 1);
        MetricKnowledgeRuntime runtime = new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_MAIN,
                Map.of(1002L, definition), null, 12000);
        List<org.springframework.ai.chat.messages.Message> messages = List.of(
                new UserMessage("历史问题"), new AssistantMessage("历史回答"));
        MetricKnowledgeInterceptor interceptor = new MetricKnowledgeInterceptor("MAIN");
        ModelRequest request = ModelRequest.builder()
                .systemMessage(new SystemMessage("基础提示"))
                .messages(messages)
                .context(Map.of(MetricKnowledgeRuntime.METADATA_KEY, runtime))
                .build();
        ModelRequest[] captured = new ModelRequest[1];
        interceptor.interceptModel(request, intercepted -> {
            captured[0] = intercepted;
            assertThat(intercepted.getMessages()).hasSize(2);
            assertThat(intercepted.getMessages().get(0)).isSameAs(messages.get(0));
            assertThat(intercepted.getMessages().get(1)).isSameAs(messages.get(1));
            assertThat(intercepted.getSystemMessage().getText())
                    .contains("基础提示", MetricKnowledgeRenderer.MARKER, "可用库存", "公式：账面 − 锁定");
            return new ModelResponse("ok");
        });

        ModelRequest second = ModelRequest.builder(captured[0])
                .systemMessage(new SystemMessage(captured[0].getSystemMessage().getText()))
                .build();
        interceptor.interceptModel(second, intercepted -> {
            String system = intercepted.getSystemMessage().getText();
            assertThat(system.indexOf(MetricKnowledgeRenderer.MARKER))
                    .isEqualTo(system.lastIndexOf(MetricKnowledgeRenderer.MARKER));
            assertThat(intercepted.getMessages()).hasSize(2);
            return new ModelResponse("ok");
        });
    }

    @Test
    void rendersTargetAgentTemplateAndSkipsEmptyDefinitions() {
        MetricDefinition definition = new MetricDefinition(1005L, "库存金额", "库存资金占用", "库存 × 参考价",
                List.of(new com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDependency(
                        "依赖", List.of("stock_bill"), "按 confirmed_at 汇总")),
                List.of("要求"), "元", "warehouse", 1, 1);
        var snapshot = com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot.of("stock_bill(id, confirmed_at)",
                List.of(new com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot.Table(
                        "stock_bill", "库存流水", "warehouse", false, "id")),
                Map.of("stock_bill", List.of(
                        new com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot.Column("confirmed_at", false, false))));
        MetricKnowledgeRuntime runtime = new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_MAIN,
                Map.of(1005L, definition), snapshot, 12000, List.of());
        ModelRequest request = ModelRequest.builder()
                .systemMessage(new SystemMessage("基础提示"))
                .messages(List.of())
                .context(Map.of(MetricKnowledgeRuntime.METADATA_KEY, runtime))
                .build();
        new MetricKnowledgeInterceptor(MetricKnowledgeRuntime.AGENT_ANALYSIS).interceptModel(request,
                intercepted -> {
                    assertThat(intercepted.getSystemMessage().getText())
                            .contains("以下为企业标准指标口径", "1) 依赖", "stock_bill", "confirmed_at")
                            .doesNotContain("以下为当前会话已确认的企业指标口径");
                    return new ModelResponse("ok");
                });

        MetricKnowledgeRuntime empty = new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_MAIN,
                Map.of(), null, 12000);
        ModelRequest emptyRequest = ModelRequest.builder()
                .systemMessage(new SystemMessage("基础提示"))
                .messages(List.of())
                .context(Map.of(MetricKnowledgeRuntime.METADATA_KEY, empty))
                .build();
        new MetricKnowledgeInterceptor("MAIN").interceptModel(emptyRequest, intercepted -> {
            assertThat(intercepted.getSystemMessage().getText()).isEqualTo("基础提示");
            return new ModelResponse("ok");
        });
    }

    @Test
    void doesNothingWhenRuntimeAbsent() {
        ModelRequest request = ModelRequest.builder()
                .systemMessage(new SystemMessage("基础提示"))
                .messages(List.of())
                .context(Map.of())
                .build();
        MetricKnowledgeInterceptor interceptor = new MetricKnowledgeInterceptor("MAIN");
        interceptor.interceptModel(request, intercepted -> {
            assertThat(intercepted.getSystemMessage().getText()).isEqualTo("基础提示");
            return new ModelResponse("ok");
        });
    }
}
