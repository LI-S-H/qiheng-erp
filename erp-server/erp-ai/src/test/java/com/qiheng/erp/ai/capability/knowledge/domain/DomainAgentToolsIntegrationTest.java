package com.qiheng.erp.ai.capability.knowledge.domain;






import com.qiheng.erp.ai.agent.knowledge.tool.ReadDomainKnowledgeTool;
import com.qiheng.erp.ai.agent.knowledge.tool.SearchDomainKnowledgeTool;
import com.qiheng.erp.ai.agent.knowledge.hook.DomainStateHook;
import com.qiheng.erp.ai.agent.knowledge.interceptor.DomainKnowledgeInterceptor;
import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.runtime.interceptor.TrustedToolContextInterceptor;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 测试真实工具在 SAA agent 中的同轮状态写回、ToolResponse 可见性和系统提示不重复。 */
class DomainAgentToolsIntegrationTest {

    @Test
    void searchResponseIsVisibleOnlyInToolMessages() throws Exception {
        var mapper = new ObjectMapper();
        AiDomainKnowledgeProperties properties = new AiDomainKnowledgeProperties(true, "ai_domain_knowledge",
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
                new AiDomainKnowledgeProperties.Context(17000, 2000, 6000),
                new AiDomainKnowledgeProperties.Sync(300));
        DomainKnowledgeBlock oldBlock = new DomainKnowledgeBlock(201, 10, 1, null, "历史知识",
                "文档 > 历史知识", "历史知识正文", "h201", 20, 1, true);
        DomainKnowledgeBlock newBlock = new DomainKnowledgeBlock(301, 10, 1, null, "新检索知识",
                "文档 > 新检索知识", "新检索知识正文", "h301", 20, 2, true);
        DomainKnowledgeService service = mock(DomainKnowledgeService.class);
        var trace = new DomainTurnTrace("tool", DomainQueryDecision.retrieve("改写", false, null, "m", 1),
                new DomainRetrievalTrace("tool", "库存积压", "改写", true, false, null, 0, 0, List.of(),
                        List.of(), List.of(), 0.6, List.of(), List.of(301L), List.of(), "m", false, false,
                        false, List.of(), 1, 2, 3), List.of(301L), List.of(), List.of(), Map.of(), List.of(),
                0, 0, List.of(), 5);
        when(service.searchForToolByRefs(anyString(), any())).thenReturn(new DomainToolOutcome(
                List.of(newBlock), trace, List.of(), null, null, false));
        var runtime = new DomainKnowledgeRuntime(DomainKnowledgeRuntime.AGENT_MAIN, Map.of(201L, oldBlock),
                17000, 2000, List.of(), true, Set.of(), Set.of(), Set.of());
        var searchTool = new SearchDomainKnowledgeTool(service, properties, mapper, null);
        var readTool = new ReadDomainKnowledgeTool(service, properties, mapper, null);
        CopyOnWriteArrayList<Prompt> prompts = new CopyOnWriteArrayList<>();
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            prompts.add(prompt);
            boolean hasToolResponse = prompt.getInstructions().stream()
                    .anyMatch(ToolResponseMessage.class::isInstance);
            if (!hasToolResponse) {
                var call = new AssistantMessage.ToolCall("call-1", "function", "search_domain_knowledge",
                        "{\"query\":\"库存积压原因\"}");
                return Flux.just(new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                        .content("搜索知识").toolCalls(List.of(call)).build()))));
            }
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("完成回答")))));
        });
        var agent = ReactAgent.builder().name("domain-tools-it").model(model).systemPrompt("主系统")
                .methodTools(searchTool, readTool)
                .hooks(new DomainStateHook())
                .interceptors(new TrustedToolContextInterceptor(),
                        new DomainKnowledgeInterceptor(DomainKnowledgeRuntime.AGENT_MAIN))
                .saver(new MemorySaver()).releaseThread(false).build();
        String threadId = "domain-tools:" + UUID.randomUUID();
        var config = RunnableConfig.builder().threadId(threadId)
                .addMetadata(AgentToolContext.TRUSTED_CONTEXT, new AgentToolContext(7L, 9L, "2026-12-29"))
                .addMetadata(DomainKnowledgeRuntime.METADATA_KEY, runtime)
                .addMetadata("runId", "run-1").build();
        agent.stream("仓库积压为什么补货", config).collectList().block(Duration.ofSeconds(20));
        assertThat(prompts).hasSize(2);
        String firstSystem = prompts.get(0).getSystemMessage().getText();
        assertThat(firstSystem).contains("历史知识正文").doesNotContain("新检索知识正文");
        String secondSystem = prompts.get(1).getSystemMessage().getText();
        assertThat(secondSystem).contains("历史知识正文").doesNotContain("新检索知识正文");
        List<Message> secondMessages = new ArrayList<>(prompts.get(1).getInstructions());
        ToolResponseMessage toolResponse = secondMessages.stream().filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast).findFirst().orElseThrow();
        assertThat(toolResponse.getResponses().getFirst().responseData())
                .contains("新检索知识正文", "301", "新检索知识");
        Object persisted = agent.getAndCompileGraph().getState(config).state().data()
                .get(DomainKnowledgeRuntime.STATE_KEY);
        Map<Long, DomainKnowledgeBlock> restored = DomainContextState.read(persisted, mapper);
        assertThat(restored).containsOnlyKeys(201L);
    }
}
