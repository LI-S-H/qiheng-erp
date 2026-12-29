package com.qiheng.erp.ai.agent.runtime.context;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.hook.messages.AgentCommand;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.config.properties.AiContextProperties;
import com.qiheng.erp.ai.shared.text.TokenEstimator;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.metadata.ChatGenerationMetadata;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 操作流程知识区计入压缩阈值但不进入摘要模型输入；压缩后清除工具已展示记录。 */
class ProcessKnowledgeCompressionTest {

    private static final String SUMMARY = "## 目标\n整理流程\n## 工作状态\n已分析\n## 下一步\n继续";

    @Test
    void processKnowledgeTokensTriggerCompressionAndClearToolShown() throws Exception {
        ChatModel model = mock(ChatModel.class);
        var metadata = ChatGenerationMetadata.builder().finishReason("stop").build();
        when(model.call(any(Prompt.class))).thenReturn(
                new ChatResponse(List.of(new Generation(new AssistantMessage(SUMMARY), metadata))));
        List<Message> messages = List.of(
                new UserMessage("第一轮：" + "内容".repeat(80)),
                new AssistantMessage("第一轮回复：" + "内容".repeat(80)),
                new UserMessage("第二轮：" + "内容".repeat(80)),
                new AssistantMessage("第二轮回复：" + "内容".repeat(80)),
                new UserMessage("现在"),
                new AssistantMessage("好的"));
        int messageTokens = TokenEstimator.estimate(messages);
        ProcessKnowledge knowledge = new ProcessKnowledge(3001L, "PROCESS", "PURCHASE_ORDER", "", "采购订单流程",
                List.of(), "说明", "流程正文" + "规则".repeat(80), 1, 1);
        var runtime = new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN, Map.of(3001L, knowledge),
                10000, 2000, List.of(), true, Set.of(3001L), Set.of(), List.of());
        runtime.markToolShown(Map.of(3002L, 1));
        int knowledgeTokens = runtime.rendered().tokens();
        assertThat(knowledgeTokens).isPositive();
        var hook = new ContextCompressionHook(model,
                new AiContextProperties(true, messageTokens + 1, 12, 2, false, "flash", 60, 8000, 10_000,
                        100, 200), "摘要系统", null);
        RunnableConfig plain = RunnableConfig.builder().threadId("process-compression").build();
        assertThat(compressed(hook.beforeModel(messages, plain))).isNull();
        verifyNoInteractions(model);

        RunnableConfig withProcess = RunnableConfig.builder(plain)
                .addMetadata(ProcessKnowledgeRuntime.METADATA_KEY, runtime).build();
        List<Message> result = compressed(hook.beforeModel(messages, withProcess));
        assertThat(result).hasSize(3);
        assertThat(result.getFirst().getText()).startsWith(ContextCompressionHook.SUMMARY_PREFIX);
        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(model).call(captor.capture());
        String summaryInput = captor.getValue().getInstructions().stream().map(Message::getText)
                .reduce("", (left, right) -> left + "\n" + right);
        assertThat(summaryInput).doesNotContain("【ERP 操作流程知识】", "流程正文");
        assertThat(captor.getValue().getSystemMessage().getText()).doesNotContain("流程正文");
        assertThat(runtime.toolShownVersions()).isEmpty();
        assertThat(runtime.visibleVersions()).containsEntry(3001L, 1).doesNotContainKey(3002L);
    }

    @SuppressWarnings("unchecked")
    private static List<Message> compressed(AgentCommand command) throws ReflectiveOperationException {
        Field field = AgentCommand.class.getDeclaredField("messages");
        field.setAccessible(true);
        return (List<Message>) field.get(command);
    }
}
