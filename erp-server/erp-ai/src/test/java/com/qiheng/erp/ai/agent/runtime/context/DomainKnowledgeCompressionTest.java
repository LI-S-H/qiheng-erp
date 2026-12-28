package com.qiheng.erp.ai.agent.runtime.context;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.hook.messages.AgentCommand;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeBlock;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeRuntime;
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
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 领域知识区计入压缩阈值，但不进入摘要模型输入；摘要后可继续注入领域知识。 */
class DomainKnowledgeCompressionTest {

    private static final String SUMMARY = "## 目标\n整理积压\n## 工作状态\n已分析\n## 下一步\n继续";

    @Test
    void domainKnowledgeTokensTriggerCompressionButStayOutOfSummary() throws Exception {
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
        DomainKnowledgeBlock block = new DomainKnowledgeBlock(301, 10, 2, null, "库存积压",
                "文档 > 库存积压", "领域知识摘要隔离正文" + "规则".repeat(80), "hash", 100, 1, true);
        var runtime = new DomainKnowledgeRuntime("MAIN", Map.of(301L, block), 17000, 2000,
                List.of(), true, Set.of(), Set.of(), Set.of());
        int knowledgeTokens = runtime.rendered().tokens();
        assertThat(knowledgeTokens).isPositive();
        var hook = new ContextCompressionHook(model,
                new AiContextProperties(true, messageTokens + 1, 12, 2, false, "flash", 60, 8000, 10_000,
                        100, 200), "摘要系统", null);
        RunnableConfig plain = RunnableConfig.builder().threadId("domain-compression").build();
        assertThat(compressed(hook.beforeModel(messages, plain))).isNull();
        verifyNoInteractions(model);

        RunnableConfig withDomain = RunnableConfig.builder(plain)
                .addMetadata(DomainKnowledgeRuntime.METADATA_KEY, runtime).build();
        List<Message> result = compressed(hook.beforeModel(messages, withDomain));
        assertThat(result).hasSize(3);
        assertThat(result.getFirst().getText()).startsWith(ContextCompressionHook.SUMMARY_PREFIX);
        ArgumentCaptor<Prompt> captor = ArgumentCaptor.forClass(Prompt.class);
        verify(model, times(1)).call(captor.capture());
        String summaryInput = captor.getValue().getInstructions().stream().map(Message::getText)
                .reduce("", (left, right) -> left + "\n" + right);
        assertThat(summaryInput).doesNotContain("领域知识摘要隔离正文", "【领域知识使用说明】");
        assertThat(captor.getValue().getSystemMessage().getText()).doesNotContain("领域知识摘要隔离正文");
        // 压缩后运行配置仍保留领域知识运行时，由拦截器重新注入系统消息
        assertThat(withDomain.metadata(DomainKnowledgeRuntime.METADATA_KEY)).contains(runtime);
    }

    @SuppressWarnings("unchecked")
    private static List<Message> compressed(AgentCommand command) throws ReflectiveOperationException {
        Field field = AgentCommand.class.getDeclaredField("messages");
        field.setAccessible(true);
        return (List<Message>) field.get(command);
    }
}
