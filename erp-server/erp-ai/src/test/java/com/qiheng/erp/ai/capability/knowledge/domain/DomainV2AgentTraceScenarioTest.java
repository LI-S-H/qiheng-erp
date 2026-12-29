package com.qiheng.erp.ai.capability.knowledge.domain;






import com.qiheng.erp.ai.agent.knowledge.tool.ReadDomainKnowledgeTool;
import com.qiheng.erp.ai.agent.knowledge.tool.SearchDomainKnowledgeTool;
import com.qiheng.erp.ai.agent.knowledge.hook.DomainStateHook;
import com.qiheng.erp.ai.agent.knowledge.interceptor.DomainKnowledgeInterceptor;
import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisSaver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.analysis.AnalysisAgentService;
import com.qiheng.erp.ai.agent.analysis.AnalysisTool;
import com.qiheng.erp.ai.agent.main.MainAgentService;
import com.qiheng.erp.ai.agent.runtime.interceptor.TrustedToolContextInterceptor;
import com.qiheng.erp.ai.business.conversation.ConversationExecutionLock;
import com.qiheng.erp.ai.business.conversation.ConversationMessageStore;
import com.qiheng.erp.ai.capability.dataset.DatasetManager;
import com.qiheng.erp.ai.capability.python.AnalysisResultStore;
import com.qiheng.erp.ai.capability.python.AnalysisResultTool;
import com.qiheng.erp.ai.capability.python.PythonAnalysisTool;
import com.qiheng.erp.ai.capability.python.PythonSandboxRuntime;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiConversation;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiConversationMapper;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.security.domain.dto.LoginUser;
import com.qiheng.erp.security.service.LoginUserService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RLock;
import org.redisson.misc.CompletableFutureWrapper;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** S03 主图/分析子图知识可见性与 S16 真实框架请求/流水边界补充场景（组件级，未验证 HTTP）。 */
class DomainV2AgentTraceScenarioTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AiDomainKnowledgeProperties properties() {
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
                new AiDomainKnowledgeProperties.Context(17000, 2000, 6000),
                new AiDomainKnowledgeProperties.Sync(300));
    }

    private DomainKnowledgeBlock block(long id, String content) {
        return new DomainKnowledgeBlock(id, 10, 2, null, "标题" + id, "文档 > 标题" + id, content,
                com.qiheng.erp.search.domain.KnowledgeTextUtils.sha256(content), 20, 1, true);
    }

    private DomainTurnTrace toolTrace(long id, String query) {
        var retrieval = new DomainRetrievalTrace("tool", query, "改写", true, false, null, 0, 0, List.of(),
                List.of(), List.of(), 0.6, List.of(), List.of(id), List.of(), "m", false, false, false, List.of(),
                1, 2, 3);
        return new DomainTurnTrace("tool", DomainQueryDecision.retrieve("改写", false, null, "m", 1), retrieval,
                List.of(id), List.of(), List.of(), Map.of(), List.of(), 0, 0, List.of(), 5);
    }

    private record TraceRow(long conversationId, String agentType, String eventType, String content) {
    }

    @Test
    void s03AndS16MainAndAnalysisShareSnapshotToolMessagesOnlyInCallerAndTracesMatch() throws Exception {
        var properties = properties();
        DomainKnowledgeBlock a = block(201, "前置知识A正文");
        DomainKnowledgeBlock b = block(301, "主图搜索B正文");
        DomainKnowledgeBlock c = block(401, "分析搜索C正文");
        var mainRuntime = new DomainKnowledgeRuntime(DomainKnowledgeRuntime.AGENT_MAIN, Map.of(201L, a), 17000,
                2000, List.of(), true, Set.of(201L), Set.of(), Set.of());

        DomainKnowledgeService service = mock(DomainKnowledgeService.class);
        List<Map<Long, DomainBlockReference>> searchVisibleIds = new CopyOnWriteArrayList<>();
        when(service.searchForToolByRefs(anyString(), any())).thenAnswer(invocation -> {
            String query = invocation.getArgument(0);
            @SuppressWarnings("unchecked")
            Map<Long, DomainBlockReference> visible = invocation.getArgument(1);
            searchVisibleIds.add(Map.copyOf(visible));
            if (query.contains("分析搜索")) {
                return new DomainToolOutcome(List.of(c), toolTrace(401L, query), List.of(), null, null, false);
            }
            return new DomainToolOutcome(List.of(b), toolTrace(301L, query), List.of(), null, null, false);
        });
        when(service.prepareTurn(eq("仓库积压怎么排查"), anyList(), any(), eq("user_turn"), eq(false)))
                .thenReturn(new DomainTurnResult(Map.of(201L, a), Map.of(201L, a), Set.of(), Set.of(), Set.of(),
                        Map.of(), List.of(), Map.of(), List.of(), true, 17000, 2000,
                        new DomainTurnTrace("user_turn", DomainQueryDecision.noRetrieval("m", 1),
                                new DomainRetrievalTrace("user_turn", "仓库积压怎么排查", null, false, false, null,
                                        0, 0, List.of(), List.of(), List.of(), 0.6, List.of(), List.of(),
                                        List.of(), "m", false, false, false, List.of(), 0, 0, 1),
                                List.of(), List.of(), List.of(), Map.of(), List.of(), 0, 0, List.of(), 1)));

        List<TraceRow> traces = new CopyOnWriteArrayList<>();
        AiAgentTraceMapper traceMapper = mock(AiAgentTraceMapper.class);
        doAnswer(invocation -> {
            traces.add(new TraceRow(invocation.getArgument(1), invocation.getArgument(3),
                    invocation.getArgument(4), invocation.getArgument(5)));
            return null;
        }).when(traceMapper).insert(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());

        var searchTool = new SearchDomainKnowledgeTool(service, properties, MAPPER, traceMapper);
        var readTool = new ReadDomainKnowledgeTool(service, properties, MAPPER, traceMapper);

        // 真实 AnalysisAgentService 子图：模型先调用领域搜索得到 C，再返回分析总结（总结不含 C 正文）。
        List<Prompt> analysisPrompts = new CopyOnWriteArrayList<>();
        ChatModel analysisModel = mock(ChatModel.class);
        AtomicInteger analysisCalls = new AtomicInteger();
        when(analysisModel.call(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            analysisPrompts.add(prompt);
            boolean hasToolResponse = prompt.getInstructions().stream()
                    .anyMatch(ToolResponseMessage.class::isInstance);
            if (!hasToolResponse) {
                var call = new AssistantMessage.ToolCall("analysis-search-1", "function", "search_domain_knowledge",
                        "{\"query\":\"分析搜索C\"}");
                return new ChatResponse(List.of(new Generation(AssistantMessage.builder().content("检索分析知识")
                        .toolCalls(List.of(call)).build())));
            }
            analysisCalls.incrementAndGet();
            return new ChatResponse(List.of(new Generation(
                    new AssistantMessage("{\"completion\":\"COMPLETED\",\"summary\":\"分析完成\"}"))));
        });
        var datasetManager = mock(DatasetManager.class);
        when(datasetManager.listReady(1L, 101L)).thenReturn(List.of());
        var resultStore = mock(AnalysisResultStore.class);
        when(resultStore.list(any(), anyString())).thenReturn(List.of());
        var analysisService = new AnalysisAgentService(analysisModel, mock(PythonAnalysisTool.class),
                mock(PythonSandboxRuntime.class), "分析提示", traceMapper, MAPPER, null, null,
                new com.qiheng.erp.ai.agent.runtime.interceptor.ToolJsonInterceptor(MAPPER), null,
                mock(AnalysisResultTool.class), datasetManager, resultStore, null, null, null, null, null, null,
                searchTool, readTool);
        var analysisTool = new AnalysisTool(analysisService);

        // 主图真实 MainAgentService + ReactAgent：主模型先工具搜 B，再交办分析子图，最后汇总。
        List<Prompt> mainPrompts = new CopyOnWriteArrayList<>();
        ChatModel mainModel = mock(ChatModel.class);
        when(mainModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            mainPrompts.add(prompt);
            long toolResponses = prompt.getInstructions().stream().filter(ToolResponseMessage.class::isInstance).count();
            if (toolResponses == 0) {
                var call = new AssistantMessage.ToolCall("main-search-1", "function", "search_domain_knowledge",
                        "{\"query\":\"主图搜索B\"}");
                return Flux.just(new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                        .content("检索主图知识").toolCalls(List.of(call)).build()))));
            }
            if (toolResponses == 1) {
                var call = new AssistantMessage.ToolCall("main-analysis-1", "function", "analyzeData",
                        "{\"goal\":\"分析库存积压\",\"context\":\"只基于会话已有范围\"}");
                return Flux.just(new ChatResponse(List.of(new Generation(AssistantMessage.builder()
                        .content("交办分析").toolCalls(List.of(call)).build()))));
            }
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("主图完成")))));
        });
        when(mainModel.call(any(Prompt.class))).thenAnswer(invocation -> new ChatResponse(List.of(
                new Generation(new AssistantMessage("主图完成")))));
        MemorySaver memorySaver = new MemorySaver();
        var mainAgent = ReactAgent.builder().name("domain-v2-s16-main").model(mainModel).systemPrompt("主系统")
                .methodTools(searchTool, analysisTool)
                .hooks(new DomainStateHook())
                .interceptors(new TrustedToolContextInterceptor(),
                        new DomainKnowledgeInterceptor(DomainKnowledgeRuntime.AGENT_MAIN))
                .saver(memorySaver).releaseThread(false).build();
        RedisSaver saverMock = mock(RedisSaver.class);
        when(saverMock.get(any(RunnableConfig.class))).thenAnswer(invocation ->
                memorySaver.get(invocation.getArgument(0)));
        AiConversationMapper conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(anyLong(), eq(1L))).thenReturn(new AiConversation());
        LoginUserService users = mock(LoginUserService.class);
        LoginUser user = new LoginUser();
        user.setPermissionCodes(List.of("*"));
        when(users.findByUserId(1L)).thenReturn(user);
        ConversationExecutionLock locks = mock(ConversationExecutionLock.class);
        RLock lock = mock(RLock.class);
        when(locks.of(anyLong())).thenReturn(lock);
        when(lock.tryLockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>(true));
        when(lock.unlockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>((Void) null));
        var mainService = new MainAgentService(mainAgent, saverMock, conversations, users, locks,
                mock(ConversationMessageStore.class), MAPPER, traceMapper, null, null, null, null, service);
        try (var context = org.mockito.Mockito.mockStatic(
                com.qiheng.erp.security.context.UserContext.class)) {
            LoginUser current = new LoginUser();
            current.setUserId(1L);
            context.when(com.qiheng.erp.security.context.UserContext::requireCurrentUser).thenReturn(current);
            mainService.streamForCurrentUser(101L, "仓库积压怎么排查").blockLast(Duration.ofSeconds(30));
        }

        // 主图/分析子图 System 均可见 A，且不含 B/C 正文。
        assertThat(mainPrompts).hasSize(3);
        for (Prompt prompt : mainPrompts) {
            String system = systemOf(prompt);
            assertThat(system).contains("前置知识A正文", "【领域知识使用说明】")
                    .doesNotContain("主图搜索B正文", "分析搜索C正文");
        }
        assertThat(analysisPrompts).hasSize(2);
        for (Prompt prompt : analysisPrompts) {
            String system = systemOf(prompt);
            assertThat(system).contains("前置知识A正文", "【领域知识使用说明】")
                    .doesNotContain("主图搜索B正文", "分析搜索C正文");
        }
        // B 仅出现在主图调用方 ToolResponse；C 仅出现在分析子图调用方 ToolResponse。
        String mainAllText = allMessagesText(mainPrompts);
        String analysisAllText = allMessagesText(analysisPrompts);
        assertThat(mainAllText).contains("主图搜索B正文").doesNotContain("分析搜索C正文");
        assertThat(analysisAllText).contains("分析搜索C正文").doesNotContain("主图搜索B正文");
        List<String> mainNonToolText = nonToolText(mainPrompts);
        List<String> analysisNonToolText = nonToolText(analysisPrompts);
        assertThat(String.join("\n", mainNonToolText)).doesNotContain("主图搜索B正文", "分析搜索C正文");
        assertThat(String.join("\n", analysisNonToolText)).doesNotContain("主图搜索B正文", "分析搜索C正文");
        // 交办分析的用户输入只有目标/范围，不带 B/C；分析图 System 中也没有 C。
        String analysisInput = analysisPrompts.getFirst().getInstructions().stream()
                .filter(UserMessage.class::isInstance).map(Message::getText)
                .reduce("", (left, right) -> left + "\n" + right);
        assertThat(analysisInput).contains("分析库存积压", "只基于会话已有范围")
                .doesNotContain("主图搜索B正文", "分析搜索C正文");
        // 工具调用传入了当前可见 ID（前置快照 A），且主/分析各自独立。
        assertThat(searchVisibleIds).hasSize(2);
        assertThat(searchVisibleIds).allMatch(ids -> ids.containsKey(201L));

        // 任务结束后主图长期 Map 只有 A；B/C 不会进入共享 Map。
        Object persisted = mainAgent.getAndCompileGraph().getState(
                RunnableConfig.builder().threadId("main:1:101").build()).state().data()
                .get(DomainKnowledgeRuntime.STATE_KEY);
        Map<Long, DomainKnowledgeBlock> restored = DomainContextState.read(persisted, MAPPER);
        assertThat(restored.keySet()).containsExactly(201L);
        assertThat(mainRuntime.blocks().keySet()).containsExactly(201L);

        // 流水：主图/分析子图均有检索和注入轨迹，且实际展示 ID 与工具结果对应。
        List<TraceRow> mainRows = traces.stream().filter(row -> "MAIN".equals(row.agentType())).toList();
        List<TraceRow> analysisRows = traces.stream().filter(row -> "ANALYSIS".equals(row.agentType())).toList();
        assertThat(mainRows).anyMatch(row -> "DOMAIN_RETRIEVAL".equals(row.eventType())
                && row.content().contains("\"user_turn\""));
        JsonNode mainToolTrace = traceOf(mainRows, "DOMAIN_RETRIEVAL", "\"trigger\":\"tool\"");
        assertThat(mainToolTrace).isNotNull();
        assertThat(longIds(mainToolTrace.path("addedIds"))).containsExactly(301L);
        JsonNode mainInjection = traceOf(mainRows, "DOMAIN_INJECTION", "renderedIds");
        assertThat(mainInjection).isNotNull();
        assertThat(longIds(mainInjection.path("renderedIds"))).containsExactly(201L);
        JsonNode analysisToolTrace = traceOf(analysisRows, "DOMAIN_RETRIEVAL", "\"trigger\":\"tool\"");
        assertThat(analysisToolTrace).isNotNull();
        assertThat(longIds(analysisToolTrace.path("addedIds"))).containsExactly(401L);
        JsonNode analysisInjection = traceOf(analysisRows, "DOMAIN_INJECTION", "renderedIds");
        assertThat(analysisInjection).isNotNull();
        assertThat(longIds(analysisInjection.path("renderedIds"))).containsExactly(201L);
        assertThat(analysisCalls.get()).isEqualTo(1);
    }

    private JsonNode traceOf(List<TraceRow> rows, String eventType, String marker) {
        return rows.stream().filter(row -> eventType.equals(row.eventType()) && row.content().contains(marker))
                .map(row -> parse(row.content())).filter(node -> node != null).findFirst().orElse(null);
    }

    private List<Long> longIds(JsonNode array) {
        List<Long> ids = new ArrayList<>();
        if (array != null && array.isArray()) {
            for (JsonNode node : array) {
                ids.add(node.asLong());
            }
        }
        return ids;
    }

    private JsonNode parse(String text) {
        try {
            return MAPPER.readTree(text);
        } catch (Exception ignored) {
            return null;
        }
    }

    private String systemOf(Prompt prompt) {
        return prompt.getSystemMessage() == null ? "" : prompt.getSystemMessage().getText();
    }

    private String allMessagesText(List<Prompt> prompts) {
        StringBuilder text = new StringBuilder();
        for (Prompt prompt : prompts) {
            for (Message message : prompt.getInstructions()) {
                text.append(message.getMessageType()).append(':').append(message.getText());
                if (message instanceof ToolResponseMessage tool) {
                    for (ToolResponseMessage.ToolResponse response : tool.getResponses()) {
                        text.append(response.responseData());
                    }
                }
                text.append('\n');
            }
        }
        return text.toString();
    }

    private List<String> nonToolText(List<Prompt> prompts) {
        List<String> values = new ArrayList<>();
        for (Prompt prompt : prompts) {
            for (Message message : prompt.getInstructions()) {
                if (!(message instanceof ToolResponseMessage)) {
                    values.add(String.valueOf(message.getText()));
                }
            }
        }
        return values;
    }
}
