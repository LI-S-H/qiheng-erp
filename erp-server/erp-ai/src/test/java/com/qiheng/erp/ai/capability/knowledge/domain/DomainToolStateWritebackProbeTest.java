package com.qiheng.erp.ai.capability.knowledge.domain;




import com.qiheng.erp.ai.agent.knowledge.hook.DomainStateHook;
import com.qiheng.erp.ai.agent.knowledge.interceptor.DomainKnowledgeInterceptor;
import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextHelper;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.annotation.Tool;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 最小验证：工具通过 SAA 原生 State 更新 Map 写入的数据同轮结束后进入 checkpoint。 */
class DomainToolStateWritebackProbeTest {

    static class ProbeTool {
        @Tool(name = "probe_write_state", description = "更新测试状态")
        public String write(String value, ToolContext toolContext) {
            Map<String, Object> update = ToolContextHelper.getStateForUpdate(toolContext)
                    .orElseThrow(() -> new IllegalStateException("缺少原生状态写回点"));
            update.put(DomainKnowledgeRuntime.STATE_KEY, Map.of("value", value));
            return "written:" + value;
        }
    }

    @Test
    void toolStateUpdateIsPersistedInSameTurnCheckpoint() throws Exception {
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            boolean hasToolResponse = prompt.getInstructions().stream()
                    .anyMatch(org.springframework.ai.chat.messages.ToolResponseMessage.class::isInstance);
            if (!hasToolResponse) {
                var toolCall = new AssistantMessage.ToolCall("call-1", "function", "probe_write_state",
                        "{\"value\":\"new-knowledge\"}");
                return Flux.just(new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                        .content("调用工具").toolCalls(List.of(toolCall)).build()))));
            }
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("完成")))));
        });
        var agent = ReactAgent.builder().name("domain-tool-state-probe").model(model).systemPrompt("系统")
                .methodTools(new ProbeTool()).hooks(new DomainStateHook())
                .interceptors(new DomainKnowledgeInterceptor(DomainKnowledgeRuntime.AGENT_MAIN))
                .saver(new MemorySaver()).releaseThread(false).build();
        var config = RunnableConfig.builder().threadId("probe:" + UUID.randomUUID()).build();
        agent.stream("测试", config).collectList().block(Duration.ofSeconds(10));
        Object persisted = agent.getAndCompileGraph().getState(config).state().data()
                .get(DomainKnowledgeRuntime.STATE_KEY);
        assertThat(persisted).isNotNull();
        assertThat(String.valueOf(persisted)).contains("new-knowledge");
    }
}
