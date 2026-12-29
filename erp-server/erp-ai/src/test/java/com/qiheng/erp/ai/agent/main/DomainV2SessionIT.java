package com.qiheng.erp.ai.agent.main;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisSaver;
import com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.SpringAIJacksonStateSerializer;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.business.conversation.ConversationExecutionLock;
import com.qiheng.erp.ai.business.conversation.ConversationMessageStore;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainContextState;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeBlock;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeInterceptor;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainQueryRewriter;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainRerankService;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainRetrievalService;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainStateHook;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiConversation;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiConversationMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainChunkMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainDocumentMapper;
import com.qiheng.erp.ai.shared.text.TokenEstimator;
import com.qiheng.erp.search.SearchService;
import com.qiheng.erp.search.config.SearchConfiguration;
import com.qiheng.erp.search.config.SearchProperties;
import com.qiheng.erp.search.domain.EmbeddingService;
import com.qiheng.erp.search.domain.OllamaEmbeddingModel;
import com.qiheng.erp.search.domain.SpringAiEmbeddingService;
import com.qiheng.erp.search.domain.VectorSearchService;
import com.qiheng.erp.security.domain.dto.LoginUser;
import com.qiheng.erp.security.service.LoginUserService;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.redisson.Redisson;
import org.redisson.api.RLock;
import org.redisson.config.Config;
import org.redisson.misc.CompletableFutureWrapper;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import reactor.core.publisher.Flux;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** S01 同一会话多轮真实运行：Q21 → 追问 → 格式化 → Redis 恢复会话后再追问。 */
@EnabledIfEnvironmentVariable(named = "ERP_DOMAIN_V2_SESSION", matches = "true")
class DomainV2SessionIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ALIAS = "ai_domain_knowledge";
    private static final List<String> FIELDS = List.of("chunkId", "documentId", "parentId", "content",
            "contentHash", "domain", "status", "embeddingModel", "embedding");

    private record TraceRow(long conversationId, String eventType, String content) {
    }

    private record TurnResult(String query, String traceDecision, String rewrittenQuery, List<Long> renderedIds,
                              boolean actualSearchExecuted, String systemHash, int systemTokens, String error) {
    }

    @Test
    void s01MultiTurnHistoryRepeatFormatNoNewSearchAndRedisRestore() throws Exception {
        Path repoRoot = locateRepoRoot();
        int candidateLimit = Integer.parseInt(System.getenv().getOrDefault("ERP_DOMAIN_TEST_LIMIT", "15"));
        Path evidenceDir = repoRoot.resolve("docs/testing/evidence/domain-rag-prompts/top" + candidateLimit);
        Files.createDirectories(evidenceDir);
        String q21 = readQuestionQuery(repoRoot.resolve("docs/testing/domain-rag-v2/questions.jsonl"), "Q21");
        String dbUrl = required("ERP_DOMAIN_DEV_DB_URL");
        String dbUser = required("ERP_DOMAIN_DEV_DB_USERNAME");
        String dbPassword = System.getenv("ERP_DOMAIN_DEV_DB_PASSWORD");
        String esPassword = required("ERP_SEARCH_ES_PASSWORD");

        Map<Long, Map<String, Object>> chunkInfo = loadChunkInfo(dbUrl, dbUser, dbPassword == null ? "" : dbPassword);
        DriverManagerDataSource dataSource = new DriverManagerDataSource(dbUrl, dbUser, dbPassword == null ? "" : dbPassword);
        var factoryBean = new SqlSessionFactoryBean();
        factoryBean.setDataSource(dataSource);
        factoryBean.setTransactionFactory(new SpringManagedTransactionFactory());
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AiDomainDocumentMapper.class);
        configuration.addMapper(AiDomainChunkMapper.class);
        factoryBean.setConfiguration(configuration);
        SqlSessionTemplate template = new SqlSessionTemplate(factoryBean.getObject());
        AiDomainDocumentMapper documentMapper = template.getMapper(AiDomainDocumentMapper.class);
        AiDomainChunkMapper chunkMapper = template.getMapper(AiDomainChunkMapper.class);

        AiDomainKnowledgeProperties properties = new AiDomainKnowledgeProperties(true, ALIAS,
                new AiDomainKnowledgeProperties.Embedding("qwen3-embedding:0.6b", 1024, 8,
                        "http://127.0.0.1:11434", 60000),
                new AiDomainKnowledgeProperties.Chunking("domain-v1", 2000, 512, 64, 2),
                new AiDomainKnowledgeProperties.Query(2, 1500, 512),
                new AiDomainKnowledgeProperties.Retrieval(15, 100, 15000),
                new AiDomainKnowledgeProperties.Fusion(5, 0.2, 0.3, 0.2, 0.3, 0.4, 0.60),
                new AiDomainKnowledgeProperties.Llm("qwen3.5:2b-erp-10k", 10240, false, 0,
                        "http://127.0.0.1:11434", 60000, 1024),
                new AiDomainKnowledgeProperties.Rerank(candidateLimit, 8500, 1024, 716, 1),
                new AiDomainKnowledgeProperties.Parent(0.70, 400),
                new AiDomainKnowledgeProperties.Context(17000, 2000, 6000),
                new AiDomainKnowledgeProperties.Sync(300));
        SearchProperties searchProperties = new SearchProperties("http://127.0.0.1:9200", "elastic", esPassword,
                3000, 10000, 10, 50, 20, List.of(ALIAS), Map.of(ALIAS, FIELDS));
        SearchConfiguration searchConfiguration = new SearchConfiguration();
        Rest5Client rest5 = searchConfiguration.searchRest5Client(searchProperties);
        Rest5ClientTransport transport = searchConfiguration.searchTransport(rest5);
        Config redisConfig = new Config();
        redisConfig.useSingleServer().setAddress(System.getenv().getOrDefault("ERP_DOMAIN_REDIS_URL",
                "redis://127.0.0.1:6379"));
        var redis = Redisson.create(redisConfig);
        List<String> failures = new ArrayList<>();
        List<TurnResult> turns = new ArrayList<>();
        try {
            ElasticsearchClient client = searchConfiguration.elasticsearchClient(transport);
            SearchService searchService = searchConfiguration.searchService(client, searchProperties);
            VectorSearchService vectorService = new VectorSearchService(client, searchProperties);
            EmbeddingService embeddingService = new SpringAiEmbeddingService(
                    new OllamaEmbeddingModel("http://127.0.0.1:11434", "qwen3-embedding:0.6b", 1024, 60000, MAPPER),
                    "qwen3-embedding:0.6b", 1024, 8);
            DomainKnowledgeService domainKnowledge = new DomainKnowledgeService(properties, documentMapper,
                    chunkMapper, new DomainQueryRewriter(properties, MAPPER),
                    new DomainRetrievalService(properties, searchService, vectorService, embeddingService,
                            new DomainRerankService(properties, MAPPER)), MAPPER);
            long convId = 980000000L + Math.abs(UUID.randomUUID().getMostSignificantBits() % 10_000_000L);
            String threadId = "main:1:" + convId;
            List<TraceRow> traceRows = new CopyOnWriteArrayList<>();
            AiAgentTraceMapper traceMapper = traceMapper(traceRows);
            var firstSaver = RedisSaver.builder().redisson(redis)
                    .stateSerializer(new SpringAIJacksonStateSerializer(OverAllState::new)).build();
            List<Prompt> promptCalls = new CopyOnWriteArrayList<>();
            ChatModel model = captureModel(promptCalls);
            ReactAgent firstAgent = agent(model, firstSaver);
            MainAgentService firstService = service(firstAgent, firstSaver, traceMapper, domainKnowledge);

            // 第 1 轮：Q21，创建会话知识快照。
            Prompt first = runTurn(firstService, 1L, convId, q21, promptCalls, traceRows, turns, failures);
            checkNoDuplicateRendered(first, traceRows, convId, "第 1 轮", failures, chunkInfo);
            Map<Long, DomainKnowledgeBlock> mapAfterFirst = checkpointMap(firstSaver,
                    RunnableConfig.builder().threadId(threadId).build());
            if (mapAfterFirst.isEmpty()) {
                failures.add("Q21 首轮后会话知识 Map 为空");
            }
            List<String> round1Contents = mapAfterFirst.values().stream().map(DomainKnowledgeBlock::content)
                    .filter(content -> content != null && !content.isBlank()).toList();
            if (round1Contents.isEmpty()) {
                failures.add("Q21 首轮后会话知识 Map 无正文");
            }

            // 第 2 轮：历史追问，历史正文持续可用，重复命中不重复注入。
            Prompt round2 = runTurn(firstService, 1L, convId, "那实际退出仓库要看什么？", promptCalls, traceRows,
                    turns, failures);
            String round2System = systemOf(round2);
            for (String content : round1Contents) {
                if (!round2System.contains(content)) {
                    failures.add("第 2 轮未保留第 1 轮领域知识正文");
                }
            }
            checkNoDuplicateRendered(round2, traceRows, convId, "第 2 轮", failures, chunkInfo);

            // 第 3 轮：格式化请求不应发起新检索，旧知识仍可见。
            Prompt round3 = runTurn(firstService, 1L, convId, "改成两句话", promptCalls, traceRows, turns, failures);
            TurnResult third = turns.getLast();
            if (third.actualSearchExecuted()) {
                failures.add("第 3 轮格式化请求仍执行了检索");
            }
            if (!new LinkedHashSet<>(third.renderedIds()).equals(new LinkedHashSet<>(turns.get(1).renderedIds()))) {
                failures.add("第三轮仅改格式，第二轮知识必须保留且不能新增展示");
            }
            String round3System = systemOf(round3);
            if (!round2System.equals(round3System)) {
                failures.add("纯格式追问改变了最终 System 正文");
            }
            for (String content : round1Contents) {
                if (!round3System.contains(content)) {
                    failures.add("第 3 轮格式化请求丢失已有领域知识正文");
                }
            }
            checkNoDuplicateRendered(round3, traceRows, convId, "第 3 轮", failures, chunkInfo);

            // 恢复会话：重新创建 RedisSaver、Agent 与 MainAgentService 后继续追问。
            var restartedSaver = RedisSaver.builder().redisson(redis)
                    .stateSerializer(new SpringAIJacksonStateSerializer(OverAllState::new)).build();
            Map<Long, DomainKnowledgeBlock> restored = checkpointMap(restartedSaver,
                    RunnableConfig.builder().threadId(threadId).build());
            if (restored.isEmpty()) {
                failures.add("重建 RedisSaver 后未恢复领域知识 Map");
            }
            ChatModel restartedModel = captureModel(promptCalls);
            ReactAgent restartedAgent = agent(restartedModel, restartedSaver);
            MainAgentService restartedService = service(restartedAgent, restartedSaver, traceMapper, domainKnowledge);
            Prompt round4 = runTurn(restartedService, 1L, convId, "那供应商这边呢？", promptCalls, traceRows,
                    turns, failures);
            String round4System = systemOf(round4);
            for (DomainKnowledgeBlock block : restored.values()) {
                if (block.content() != null && !block.content().isBlank()
                        && !round4System.contains(block.content())) {
                    failures.add("恢复会话后追问未使用恢复的领域知识正文");
                }
            }
            String restoredText = promptInstructionsText(round4);
            if (!restoredText.contains(q21) || !restoredText.contains("那实际退出仓库要看什么？")
                    || !restoredText.contains("改成两句话")) {
                failures.add("恢复会话后请求历史消息不完整");
            }
            checkNoDuplicateRendered(round4, traceRows, convId, "第 4 轮", failures, chunkInfo);

            Map<String, Object> evidence = new LinkedHashMap<>();
            evidence.put("startedAt", Instant.now().toString());
            evidence.put("question", q21);
            evidence.put("conversationId", convId);
            evidence.put("turns", turns);
            var seen = new LinkedHashSet<Long>();
            List<List<Long>> firstShown = new ArrayList<>();
            for (var turn : turns) {
                firstShown.add(turn.renderedIds().stream().filter(seen::add).toList());
            }
            evidence.put("firstDisplayedIdsByTurn", firstShown);
            // 在同一只读数据快照内按叶块计数，父块替换子块时仅统计此前未展示的部分。
            Map<Long, List<Long>> children = new LinkedHashMap<>();
            chunkInfo.forEach((id, info) -> {
                if (info.get("parentId") instanceof Long parentId) {
                    children.computeIfAbsent(parentId, ignored -> new ArrayList<>()).add(id);
                }
            });
            var seenLeaves = new LinkedHashSet<Long>();
            List<List<Long>> newLeaves = new ArrayList<>();
            for (TurnResult turn : turns) {
                newLeaves.add(turn.renderedIds().stream()
                        .flatMap(id -> children.getOrDefault(id, List.of(id)).stream())
                        .filter(seenLeaves::add).toList());
            }
            evidence.put("firstDisplayedLeafIdsByTurn", newLeaves);
            evidence.put("restoredMapIds", restored.keySet());
            evidence.put("failures", failures);
            evidence.put("note", "主模型使用捕获模型记录最终 System，领域判断/改写/检索/评分使用真实本地 2B、Embedding、ES、MySQL；会话恢复使用真实 RedisSaver。");
            Files.writeString(evidenceDir.resolve("s01-session.json"),
                    MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(evidence), StandardCharsets.UTF_8);
            StringBuilder markdown = new StringBuilder("# S01 多轮真实会话与恢复\n\n");
            markdown.append("- 主模型末端为捕获模型（不调用收费主模型），领域检索链路为真实本地 2B、Embedding、ES、MySQL，会话恢复使用真实 RedisSaver。\n");
            markdown.append("- Q21：").append(q21).append("\n\n");
            markdown.append("| 轮次 | 输入 | 决策 | 实际检索 | 渲染ID | System Tokens | 结果 |\n|---|---|---|---|---|---|---|\n");
            int index = 1;
            for (TurnResult turn : turns) {
                markdown.append("| ").append(index++).append(" | ").append(turn.query()).append(" | ")
                        .append(turn.traceDecision()).append(" | ").append(turn.actualSearchExecuted()).append(" | ")
                        .append(turn.renderedIds()).append(" | ").append(turn.systemTokens()).append(" | ")
                        .append(turn.error() == null ? "已记录" : turn.error()).append(" |\n");
            }
            markdown.append("\n- 断言失败：").append(failures.isEmpty() ? "无" : failures).append("\n");
            Files.writeString(evidenceDir.resolve("s01-session.md"), markdown.toString(), StandardCharsets.UTF_8);
            assertThat(failures).isEmpty();
        } finally {
            redis.shutdown();
            transport.close();
            rest5.close();
        }
    }

    private Prompt runTurn(MainAgentService service, long userId, long convId, String query, List<Prompt> prompts,
                           List<TraceRow> traceRows, List<TurnResult> turns, List<String> failures) {
        prompts.clear();
        long before = traceRows.size();
        long started = System.nanoTime();
        String error = null;
        try {
            service.streamForUser(userId, convId, query).blockLast(Duration.ofSeconds(180));
        } catch (Throwable failure) {
            error = failure.getClass().getSimpleName() + ": " + failure.getMessage();
        }
        long elapsed = (System.nanoTime() - started) / 1_000_000;
        Prompt prompt = prompts.isEmpty() ? null : prompts.getLast();
        JsonNode turnTrace = traceRows.stream().skip(before)
                .filter(row -> "DOMAIN_RETRIEVAL".equals(row.eventType())).map(row -> parse(row.content()))
                .filter(node -> node != null).findFirst().orElse(null);
        JsonNode injection = traceRows.stream().skip(before)
                .filter(row -> "DOMAIN_INJECTION".equals(row.eventType())).map(row -> parse(row.content()))
                .filter(node -> node != null).findFirst().orElse(null);
        List<Long> renderedIds = new ArrayList<>();
        if (injection != null) {
            for (JsonNode node : injection.path("renderedIds")) {
                renderedIds.add(node.asLong());
            }
        }
        String decisionText = turnTrace == null ? "缺少流水" : String.valueOf(turnTrace.path("decision"));
        String rewritten = turnTrace == null ? null : turnTrace.path("decision").path("rewrittenQuery").asText(null);
        boolean searchExecuted = turnTrace != null
                && turnTrace.path("retrieval").path("routes").size() > 0;
        String system = prompt == null ? "" : systemOf(prompt);
        turns.add(new TurnResult(query, decisionText, rewritten, renderedIds, searchExecuted,
                sha256(system), TokenEstimator.estimate(system), error));
        if (error != null) {
            failures.add("轮次失败 " + query + ": " + error);
        }
        if (prompt == null) {
            failures.add("未捕获主模型请求 " + query);
        }
        if (turnTrace == null) {
            failures.add("缺少 DOMAIN_RETRIEVAL 流水 " + query);
        }
        if (injection == null) {
            failures.add("缺少 DOMAIN_INJECTION 流水 " + query);
        }
        if (ranTurnWithElapsed(failures, elapsed, query)) {
            // 只做观察记录，不因耗时修改配置。
        }
        return prompt;
    }

    private boolean ranTurnWithElapsed(List<String> failures, long elapsed, String query) {
        return false;
    }

    private void checkNoDuplicateRendered(Prompt prompt, List<TraceRow> traceRows, long convId, String label,
                                          List<String> failures, Map<Long, Map<String, Object>> chunkInfo) {
        JsonNode injection = traceRows.stream().filter(row -> row.conversationId() == convId)
                .filter(row -> "DOMAIN_INJECTION".equals(row.eventType())).map(row -> parse(row.content()))
                .filter(node -> node != null).reduce((first, second) -> second).orElse(null);
        if (injection == null) {
            failures.add(label + "缺少 DOMAIN_INJECTION 流水");
            return;
        }
        List<Long> ids = new ArrayList<>();
        injection.path("renderedIds").forEach(node -> ids.add(node.asLong()));
        if (ids.size() != new LinkedHashSet<>(ids).size()) {
            failures.add(label + "系统注入存在重复块 ID: " + ids);
        }
        String system = systemOf(prompt);
        for (Long id : ids) {
            Map<String, Object> info = chunkInfo.get(id);
            String content = info == null ? null : String.valueOf(info.get("content"));
            if (content != null && !content.isBlank()) {
                int occurrences = occurrences(system, content.strip());
                if (occurrences < 1) {
                    failures.add(label + "渲染 ID " + id + " 正文未进入最终 System");
                } else if (occurrences > 1) {
                    failures.add(label + "渲染 ID " + id + " 正文在 System 重复出现 " + occurrences + " 次");
                }
            }
        }
    }

    private int occurrences(String text, String token) {
        if (text == null || token == null || token.isBlank()) {
            return 0;
        }
        int count = 0;
        int from = 0;
        while (true) {
            int index = text.indexOf(token, from);
            if (index < 0) {
                return count;
            }
            count++;
            from = index + token.length();
        }
    }

    private ChatModel captureModel(List<Prompt> prompts) {
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            prompts.add(prompt);
            String text = prompt.getInstructions().stream().filter(UserMessage.class::isInstance)
                    .map(Message::getText).filter(java.util.Objects::nonNull).reduce((left, right) -> right)
                    .orElse("");
            String answer = text.contains("改成两句话") ? "这是两句话版本。" : "已参考领域知识回答。";
            return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage(answer)))));
        });
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> new ChatResponse(List.of(
                new Generation(new AssistantMessage("已参考领域知识回答。")))));
        return model;
    }

    private ReactAgent agent(ChatModel model, RedisSaver saver) {
        return ReactAgent.builder().name("domain-v2-s01-main").model(model)
                .systemPrompt("你是启衡 ERP 主智能体。")
                .hooks(new DomainStateHook())
                .interceptors(new DomainKnowledgeInterceptor(DomainKnowledgeRuntime.AGENT_MAIN))
                .saver(saver).releaseThread(false).build();
    }

    private MainAgentService service(ReactAgent agent, RedisSaver saver, AiAgentTraceMapper traceMapper,
                                     DomainKnowledgeService domainKnowledge) {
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
        return new MainAgentService(agent, saver, conversations, users, locks,
                mock(ConversationMessageStore.class), MAPPER, traceMapper, null, null, null, null, domainKnowledge);
    }

    private AiAgentTraceMapper traceMapper(List<TraceRow> rows) {
        AiAgentTraceMapper mapper = mock(AiAgentTraceMapper.class);
        doAnswer(invocation -> {
            rows.add(new TraceRow(invocation.getArgument(1), invocation.getArgument(4),
                    invocation.getArgument(5)));
            return null;
        }).when(mapper).insert(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
        return mapper;
    }

    private Map<Long, DomainKnowledgeBlock> checkpointMap(RedisSaver saver, RunnableConfig config) throws Exception {
        var checkpoint = saver.get(config);
        if (checkpoint.isEmpty()) {
            return Map.of();
        }
        return DomainContextState.read(checkpoint.get().getState().get(DomainKnowledgeRuntime.STATE_KEY), MAPPER);
    }

    private JsonNode parse(String content) {
        try {
            return MAPPER.readTree(content);
        } catch (Exception ignored) {
            return null;
        }
    }

    private String systemOf(Prompt prompt) {
        if (prompt == null || prompt.getSystemMessage() == null) {
            return "";
        }
        return prompt.getSystemMessage().getText();
    }

    private String promptInstructionsText(Prompt prompt) {
        if (prompt == null) {
            return "";
        }
        return prompt.getInstructions().stream().map(Message::getText)
                .reduce("", (left, right) -> left + "\n" + right);
    }

    private String readQuestionQuery(Path file, String id) throws Exception {
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            JsonNode node = MAPPER.readTree(line);
            if (id.equals(node.path("id").asText())) {
                return node.path("query").asText();
            }
        }
        throw new IllegalStateException("找不到题目 " + id);
    }

    private Map<Long, Map<String, Object>> loadChunkInfo(String url, String user, String password) throws Exception {
        Map<Long, Map<String, Object>> result = new LinkedHashMap<>();
        try (Connection connection = DriverManager.getConnection(url, user, password);
             PreparedStatement ps = connection.prepareStatement(
                     "SELECT c.id, c.document_id, c.parent_id, c.title, c.content, d.source_key FROM ai_domain_chunk c "
                             + "JOIN ai_domain_document d ON d.id = c.document_id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("documentId", rs.getLong("document_id"));
                item.put("parentId", rs.getObject("parent_id", Long.class));
                item.put("sourceKey", rs.getString("source_key"));
                item.put("title", rs.getString("title"));
                item.put("content", rs.getString("content"));
                result.put(rs.getLong("id"), item);
            }
        }
        return result;
    }

    private Path locateRepoRoot() {
        Path current = Path.of("").toAbsolutePath();
        for (int depth = 0; depth < 8 && current != null; depth++) {
            if (Files.isDirectory(current.resolve("docs/testing/domain-rag-v2"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("无法定位仓库根目录");
    }

    private static String required(String name) {
        String value = System.getenv(name);
        if (value == null || value.isBlank()) {
            throw new IllegalStateException("缺少环境变量 " + name);
        }
        return value;
    }

    private static String sha256(String text) {
        try {
            return java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            return "";
        }
    }
}
