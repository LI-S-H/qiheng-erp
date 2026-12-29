package com.qiheng.erp.ai.agent.main;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisSaver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.qiheng.erp.ai.business.conversation.ConversationExecutionLock;
import com.qiheng.erp.ai.business.conversation.ConversationMessageStore;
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
import com.qiheng.erp.search.SearchIndexService;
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
import org.redisson.api.RLock;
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
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 第二轮领域知识 RAG 盲测执行器：只读取 questions.jsonl，不加载参考答案。
 *
 * <p>通过 MainAgentService → DomainKnowledgeService.prepareTurn → DomainKnowledgeRuntime →
 * DomainKnowledgeInterceptor 实际路径运行，末端使用捕获模型记录最终 System，不调用收费主模型。
 * 自动入口固定 forceSearch=false；每题独立会话和空知识快照；原始结果先落盘，离线脚本再评分。</p>
 */
@EnabledIfEnvironmentVariable(named = "ERP_DOMAIN_V2_EVAL", matches = "true")
class DomainV2EvaluationIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ALIAS = "ai_domain_knowledge";
    private static final List<String> FIELDS = List.of("chunkId", "documentId", "parentId", "content",
            "contentHash", "domain", "status", "embeddingModel", "embedding");
    private static final long USER_ID = 1L;

    private record TraceRow(long conversationId, String taskId, String agentType, String eventType, String content) {
    }

    private record Question(String id, String query, List<Message> history) {
    }

    private record ChunkInfo(long id, long documentId, String sourceKey, Long parentId, String parentSourceKey,
                             String title, String sectionPath, String content, String contentHash, int tokenCount,
                             boolean searchable) {
    }

    @Test
    void runBlindEvaluationAndWriteRawEvidence() throws Exception {
        Path repoRoot = locateRepoRoot();
        int candidateLimit = Integer.parseInt(System.getenv().getOrDefault("ERP_DOMAIN_TEST_LIMIT", "15"));
        Path evidenceDir = repoRoot.resolve("docs/testing/evidence/domain-rag-prompts/top" + candidateLimit);
        Files.createDirectories(evidenceDir);
        Path questionFile = repoRoot.resolve("docs/testing/domain-rag-v2/questions.jsonl");
        List<Question> questions = readQuestions(questionFile);
        String idFilter = System.getenv("ERP_DOMAIN_V2_EVAL_IDS");
        String limit = System.getenv("ERP_DOMAIN_V2_EVAL_LIMIT");
        if (idFilter != null && !idFilter.isBlank()) {
            List<String> allowed = List.of(idFilter.split(","));
            questions = questions.stream().filter(item -> allowed.contains(item.id())).toList();
        }
        if (limit != null && !limit.isBlank()) {
            questions = questions.subList(0, Math.min(questions.size(), Integer.parseInt(limit)));
        }
        assertThat(questions).isNotEmpty();

        String dbUrl = required("ERP_DOMAIN_DEV_DB_URL");
        String dbUser = required("ERP_DOMAIN_DEV_DB_USERNAME");
        String dbPassword = System.getenv("ERP_DOMAIN_DEV_DB_PASSWORD");
        String esPassword = required("ERP_SEARCH_ES_PASSWORD");
        String outputName = System.getenv().getOrDefault("ERP_DOMAIN_V2_EVAL_OUTPUT", "raw.jsonl");

        Map<String, ChunkInfo> chunks = loadChunks(dbUrl, dbUser, dbPassword == null ? "" : dbPassword);
        Map<String, Object> baseline = loadBaseline(dbUrl, dbUser, dbPassword == null ? "" : dbPassword,
                questionFile, questions.size());
        baseline.put("modelTags", ollamaTags());

        DriverManagerDataSource dataSource = new DriverManagerDataSource(dbUrl, dbUser, dbPassword == null ? "" : dbPassword);
        var factoryBean = new SqlSessionFactoryBean();
        factoryBean.setDataSource(dataSource);
        factoryBean.setTransactionFactory(new SpringManagedTransactionFactory());
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AiDomainDocumentMapper.class);
        configuration.addMapper(AiDomainChunkMapper.class);
        factoryBean.setConfiguration(configuration);
        SqlSessionFactory sessionFactory = factoryBean.getObject();
        SqlSessionTemplate template = new SqlSessionTemplate(sessionFactory);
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
        baseline.put("retrievalConfig", retrievalConfig(properties));

        SearchProperties searchProperties = new SearchProperties("http://127.0.0.1:9200", "elastic", esPassword,
                3000, 10000, 10, 50, 20, List.of(ALIAS), Map.of(ALIAS, FIELDS));
        SearchConfiguration searchConfiguration = new SearchConfiguration();
        Rest5Client rest5 = searchConfiguration.searchRest5Client(searchProperties);
        Rest5ClientTransport transport = searchConfiguration.searchTransport(rest5);
        WriteResultWriter writer = new WriteResultWriter(evidenceDir.resolve(outputName));
        List<String> failures = new ArrayList<>();
        try {
            ElasticsearchClient client = searchConfiguration.elasticsearchClient(transport);
            SearchService searchService = searchConfiguration.searchService(client, searchProperties);
            VectorSearchService vectorService = new VectorSearchService(client, searchProperties);
            EmbeddingService embeddingService = new SpringAiEmbeddingService(
                    new OllamaEmbeddingModel("http://127.0.0.1:11434", "qwen3-embedding:0.6b", 1024, 60000, MAPPER),
                    "qwen3-embedding:0.6b", 1024, 8);
            var rewriter = new DomainQueryRewriter(properties, MAPPER);
            var rerank = new DomainRerankService(properties, MAPPER);
            var retrieval = new DomainRetrievalService(properties, searchService, vectorService, embeddingService, rerank);
            DomainKnowledgeService domainKnowledge = new DomainKnowledgeService(properties, documentMapper,
                    chunkMapper, rewriter, retrieval, MAPPER);

            MemorySaver memorySaver = new MemorySaver();
            AtomicReference<Prompt> capturedPrompt = new AtomicReference<>();
            AtomicLong captureNanos = new AtomicLong();
            List<Prompt> promptCalls = new CopyOnWriteArrayList<>();
            ChatModel model = mock(ChatModel.class);
            when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
                Prompt prompt = invocation.getArgument(0);
                promptCalls.add(prompt);
                if (capturedPrompt.get() == null) {
                    capturedPrompt.set(prompt);
                    captureNanos.set(System.nanoTime());
                }
                return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("已收到领域知识。")))));
            });
            when(model.call(any(Prompt.class))).thenAnswer(invocation -> new ChatResponse(List.of(
                    new Generation(new AssistantMessage("已收到领域知识。")))));
            ReactAgent agent = ReactAgent.builder().name("domain-v2-eval-main").model(model)
                    .systemPrompt("你是启衡 ERP 主智能体。")
                    .hooks(new DomainStateHook())
                    .interceptors(new DomainKnowledgeInterceptor(DomainKnowledgeRuntime.AGENT_MAIN))
                    .saver(memorySaver).releaseThread(false).build();

            RedisSaver saver = mock(RedisSaver.class);
            when(saver.get(any(RunnableConfig.class))).thenAnswer(invocation ->
                    memorySaver.get(invocation.getArgument(0)));
            AiConversationMapper conversations = mock(AiConversationMapper.class);
            when(conversations.selectOwned(anyLong(), eq(USER_ID))).thenReturn(new AiConversation());
            LoginUserService users = mock(LoginUserService.class);
            LoginUser user = new LoginUser();
            user.setPermissionCodes(List.of("*"));
            when(users.findByUserId(USER_ID)).thenReturn(user);
            ConversationExecutionLock locks = mock(ConversationExecutionLock.class);
            RLock lock = mock(RLock.class);
            when(locks.of(anyLong())).thenReturn(lock);
            when(lock.tryLockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>(true));
            when(lock.unlockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>((Void) null));
            List<TraceRow> traces = new CopyOnWriteArrayList<>();
            AiAgentTraceMapper traceMapper = mock(AiAgentTraceMapper.class);
            doAnswer(invocation -> {
                traces.add(new TraceRow(invocation.getArgument(1), invocation.getArgument(2),
                        invocation.getArgument(3), invocation.getArgument(4), invocation.getArgument(5)));
                return null;
            }).when(traceMapper).insert(anyLong(), anyLong(), anyString(), anyString(), anyString(), anyString());
            MainAgentService service = new MainAgentService(agent, saver, conversations, users, locks,
                    mock(ConversationMessageStore.class), MAPPER, traceMapper, null, null, null, null,
                    domainKnowledge);

            int sequence = 0;
            for (Question question : questions) {
                sequence++;
                long convId = 930000000L + sequence;
                String threadId = "main:" + USER_ID + ":" + convId;
                RunnableConfig baseConfig = RunnableConfig.builder().threadId(threadId).build();
                if (!question.history().isEmpty()) {
                    seedHistory(agent, memorySaver, baseConfig, question.id(), question.history());
                }
                capturedPrompt.set(null);
                captureNanos.set(0);
                promptCalls.clear();
                long startNanos = System.nanoTime();
                Instant startedAt = Instant.now();
                String failureReason = null;
                try {
                    service.streamForUser(USER_ID, convId, question.query())
                            .blockLast(Duration.ofSeconds(180));
                } catch (Throwable error) {
                    failureReason = error.getClass().getSimpleName() + ": " + safeMessage(error);
                }
                long endNanos = System.nanoTime();
                if (capturedPrompt.get() == null && failureReason == null) {
                    failureReason = "主模型请求未捕获";
                }
                Prompt prompt = capturedPrompt.get();
                long toSystemNanos = captureNanos.get() > 0 ? captureNanos.get() - startNanos : 0;
                Map<String, Object> raw = buildRaw(question, sequence, startedAt, failureReason, prompt, promptCalls,
                        toSystemNanos, endNanos - startNanos, traces, convId, chunks, memorySaver, baseConfig);
                writer.write(raw);
                if (failureReason != null) {
                    failures.add(question.id() + ": " + failureReason);
                }
            }
            baseline.put("executedCount", questions.size());
            baseline.put("filteredIds", idFilter == null ? "" : idFilter);
            baseline.put("failures", failures);
            baseline.put("finishedAt", Instant.now().toString());
            Files.writeString(evidenceDir.resolve(outputName.replace(".jsonl", "-meta.json")),
                    MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(baseline), StandardCharsets.UTF_8);
        } finally {
            writer.close();
            transport.close();
            rest5.close();
        }
    }

    private void seedHistory(ReactAgent agent, MemorySaver memorySaver, RunnableConfig config, String id,
                             List<Message> history) {
        try {
            agent.getAndCompileGraph().updateState(config, Map.of("messages", history));
        } catch (Exception error) {
            try {
                memorySaver.put(config, com.alibaba.cloud.ai.graph.checkpoint.Checkpoint.builder()
                        .id("seed-" + id).nodeId("seed").nextNodeId("__START__")
                        .state(Map.of("messages", history)).build());
            } catch (Exception putError) {
                throw new IllegalStateException("预置历史消息失败 " + id, putError);
            }
        }
    }

    private Map<String, Object> buildRaw(Question question, int sequence, Instant startedAt, String failureReason,
                                         Prompt prompt, List<Prompt> promptCalls, long toSystemNanos, long totalNanos,
                                         List<TraceRow> allTraces, long convId, Map<String, ChunkInfo> chunks,
                                         MemorySaver memorySaver, RunnableConfig baseConfig) {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("id", question.id());
        raw.put("seq", sequence);
        raw.put("mode", "auto");
        raw.put("forceSearch", false);
        raw.put("query", question.query());
        raw.put("historyMessageCount", question.history().size());
        raw.put("startedAt", startedAt.toString());
        raw.put("failureReason", failureReason);
        List<TraceRow> rows = allTraces.stream().filter(row -> row.conversationId() == convId).toList();
        TraceRow retrievalRow = rows.stream().filter(row -> "DOMAIN_RETRIEVAL".equals(row.eventType())
                && "MAIN".equals(row.agentType())).findFirst().orElse(null);
        TraceRow injectionRow = rows.stream().filter(row -> "DOMAIN_INJECTION".equals(row.eventType())
                && "MAIN".equals(row.agentType())).findFirst().orElse(null);
        JsonNode turn = null;
        JsonNode injection = null;
        if (retrievalRow != null) {
            try {
                turn = MAPPER.readTree(retrievalRow.content());
            } catch (Exception ignored) {
                failureReason = failureReason == null ? "DOMAIN_RETRIEVAL 流水解析失败" : failureReason;
            }
        }
        if (injectionRow != null) {
            try {
                injection = MAPPER.readTree(injectionRow.content());
            } catch (Exception ignored) {
                failureReason = failureReason == null ? "DOMAIN_INJECTION 流水解析失败" : failureReason;
            }
        }
        if (turn == null) {
            raw.put("decision", null);
            raw.put("rewrittenQuery", null);
            raw.put("execution", Map.of("actualSearchExecuted", false));
            raw.put("failureReason", failureReason == null ? "缺少 DOMAIN_RETRIEVAL 流水" : failureReason);
            raw.put("displayedIds", List.of());
            raw.put("omittedIds", List.of());
            raw.put("routeIds", Map.of());
            raw.put("routes", List.of());
            raw.put("rrfCandidates", List.of());
            raw.put("scored", List.of());
            raw.put("finalScoreTop5", List.of());
            raw.put("timings", timings(toSystemNanos, totalNanos, null, null));
            raw.put("systemEvidence", systemEvidence(prompt, question, List.of(), chunks, promptCalls.size()));
            return raw;
        }
        JsonNode decision = turn.path("decision");
        JsonNode retrieval = turn.path("retrieval");
        raw.put("decision", MAPPER.convertValue(decision, Map.class));
        raw.put("rewrittenQuery", decision.path("rewrittenQuery").isNull() ? null
                : decision.path("rewrittenQuery").asText(null));
        raw.put("execution", execution(decision, retrieval));
        raw.put("failureReason", failureReason);

        Map<String, List<Long>> routeIds = new LinkedHashMap<>();
        List<Map<String, Object>> routes = new ArrayList<>();
        for (JsonNode route : retrieval.path("routes")) {
            List<Long> ids = new ArrayList<>();
            List<Map<String, Object>> hits = new ArrayList<>();
            for (JsonNode hit : route.path("hits")) {
                long chunkId = hit.path("id").asLong();
                ids.add(chunkId);
                Map<String, Object> hitInfo = new LinkedHashMap<>();
                hitInfo.put("id", chunkId);
                hitInfo.put("rank", hit.path("rank").asInt());
                hitInfo.put("score", hit.path("score").isNull() ? null : hit.path("score").asDouble());
                hitInfo.put("documentId", hit.path("documentId").asLong());
                hitInfo.put("parentId", hit.path("parentId").isNull() ? null : hit.path("parentId").asLong());
                ChunkInfo info = chunks.get(String.valueOf(chunkId));
                hitInfo.put("sourceKey", info == null ? null : info.sourceKey());
                hitInfo.put("parentSourceKey", info == null ? null : info.parentSourceKey());
                hits.add(hitInfo);
            }
            String source = route.path("source").asText();
            routeIds.put(source, ids);
            Map<String, Object> routeInfo = new LinkedHashMap<>();
            routeInfo.put("source", source);
            routeInfo.put("failed", route.path("failed").asBoolean());
            routeInfo.put("error", route.path("error").isNull() ? null : route.path("error").asText());
            routeInfo.put("tookMillis", route.path("tookMillis").asLong());
            routeInfo.put("hitIds", ids);
            routeInfo.put("hits", hits);
            routes.add(routeInfo);
        }
        raw.put("routeIds", routeIds);
        raw.put("routes", routes);

        List<Map<String, Object>> rrfCandidates = new ArrayList<>();
        for (JsonNode candidate : retrieval.path("candidates")) {
            Map<String, Object> item = candidateSummary(candidate.path("id").asLong(), chunks);
            item.put("retrievalScore", candidate.path("retrievalScore").isNull() ? null
                    : candidate.path("retrievalScore").asDouble());
            item.put("provenances", MAPPER.convertValue(candidate.path("provenances"), List.class));
            rrfCandidates.add(item);
        }
        raw.put("rrfCandidates", rrfCandidates);

        List<Map<String, Object>> scored = new ArrayList<>();
        List<Map<String, Object>> passed = new ArrayList<>();
        for (JsonNode score : retrieval.path("scores")) {
            Map<String, Object> item = candidateSummary(score.path("id").asLong(), chunks);
            item.put("retrievalScore", score.path("retrievalScore").isNull() ? null
                    : score.path("retrievalScore").asDouble());
            item.put("modelScore", score.path("modelScore").isNull() ? null : score.path("modelScore").asDouble());
            item.put("finalScore", score.path("finalScore").isNull() ? null : score.path("finalScore").asDouble());
            item.put("passed", score.path("passed").asBoolean());
            item.put("reason", score.path("reason").isNull() ? null : score.path("reason").asText());
            scored.add(item);
            if (item.get("passed") != null && Boolean.TRUE.equals(item.get("passed"))) {
                passed.add(new LinkedHashMap<>(item));
            }
        }
        passed.sort((left, right) -> {
            double lf = left.get("finalScore") == null ? -1 : ((Number) left.get("finalScore")).doubleValue();
            double rf = right.get("finalScore") == null ? -1 : ((Number) right.get("finalScore")).doubleValue();
            int compare = Double.compare(rf, lf);
            if (compare != 0) {
                return compare;
            }
            long li = ((Number) left.get("id")).longValue();
            long ri = ((Number) right.get("id")).longValue();
            return Long.compare(li, ri);
        });
        raw.put("scored", scored);
        raw.put("finalScoreTop5", passed.stream().limit(5).toList());
        raw.put("passedIdsRawOrder", MAPPER.convertValue(retrieval.path("passedIds"), List.class));
        raw.put("rehitIds", MAPPER.convertValue(retrieval.path("rehitIds"), List.class));
        raw.put("rerank", Map.of(
                "model", retrieval.path("rerankModel").asText(),
                "allRoutesFailed", retrieval.path("allRoutesFailed").asBoolean(),
                "rerankAllFailed", retrieval.path("rerankAllFailed").asBoolean(),
                "partialFailure", retrieval.path("partialFailure").asBoolean(),
                "threshold", retrieval.path("threshold").asDouble(),
                "warnings", MAPPER.convertValue(retrieval.path("warnings"), List.class),
                "rerankBatches", MAPPER.convertValue(retrieval.path("rerankBatches"), List.class)));
        raw.put("merge", Map.of(
                "addedIds", MAPPER.convertValue(turn.path("addedIds"), List.class),
                "upgradedIds", MAPPER.convertValue(turn.path("upgradedIds"), List.class),
                "rehitIds", MAPPER.convertValue(turn.path("rehitIds"), List.class),
                "coverageByParent", MAPPER.convertValue(turn.path("coverageByParent"), Map.class),
                "invalidCandidateIds", MAPPER.convertValue(turn.path("invalidCandidateIds"), List.class),
                "historyTurns", turn.path("historyTurns").asInt(),
                "knownTopicCount", turn.path("knownTopicCount").asInt(),
                "warnings", MAPPER.convertValue(turn.path("warnings"), List.class)));

        List<Long> renderedIds = new ArrayList<>();
        List<Long> omittedIds = new ArrayList<>();
        if (injection != null) {
            renderedIds = longList(injection.path("renderedIds"));
            omittedIds = longList(injection.path("omittedIds"));
        }
        raw.put("displayedIds", renderedIds);
        raw.put("omittedIds", omittedIds);
        List<Map<String, Object>> displayedBlocks = new ArrayList<>();
        List<String> displayedSources = new ArrayList<>();
        for (Long id : renderedIds) {
            ChunkInfo info = chunks.get(String.valueOf(id));
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", id);
            item.put("documentId", info == null ? null : info.documentId());
            item.put("sourceKey", info == null ? null : info.sourceKey());
            item.put("parentId", info == null ? null : info.parentId());
            item.put("parentSourceKey", info == null ? null : info.parentSourceKey());
            item.put("title", info == null ? null : info.title());
            item.put("sectionPath", info == null ? null : info.sectionPath());
            item.put("contentHash", info == null ? null : info.contentHash());
            item.put("tokenCount", info == null ? 0 : info.tokenCount());
            item.put("searchable", info != null && info.searchable());
            String content = info == null ? "" : info.content();
            item.put("contentLength", content.length());
            item.put("contentClip", content.length() > 240 ? content.substring(0, 240) + "…" : content);
            displayedBlocks.add(item);
            if (info != null && info.sourceKey() != null && !displayedSources.contains(info.sourceKey())) {
                displayedSources.add(info.sourceKey());
            }
        }
        raw.put("displayedBlocks", displayedBlocks);
        raw.put("displayedSources", displayedSources);
        raw.put("injection", injection == null ? null : MAPPER.convertValue(injection, Map.class));
        raw.put("timings", timings(toSystemNanos, totalNanos, turn, retrieval));
        raw.put("systemEvidence", systemEvidence(prompt, question, renderedIds, chunks, promptCalls.size()));
        raw.put("failureReason", failureReason);
        return raw;
    }

    private Map<String, Object> execution(JsonNode decision, JsonNode retrieval) {
        Map<String, Object> execution = new LinkedHashMap<>();
        boolean degraded = decision.path("degraded").asBoolean(false);
        boolean decisionNeed = decision.path("needRetrieval").asBoolean(false);
        execution.put("modelDecisionNeedRetrieval", decisionNeed);
        execution.put("decisionDegraded", degraded);
        execution.put("decisionError", decision.path("error").isNull() ? null : decision.path("error").asText());
        execution.put("actualSearchExecuted", retrieval.path("routes").size() > 0);
        execution.put("routeCount", retrieval.path("routes").size());
        execution.put("allRoutesFailed", retrieval.path("allRoutesFailed").asBoolean(false));
        execution.put("rerankAllFailed", retrieval.path("rerankAllFailed").asBoolean(false));
        return execution;
    }

    private Map<String, Object> candidateSummary(long id, Map<String, ChunkInfo> chunks) {
        ChunkInfo info = chunks.get(String.valueOf(id));
        Map<String, Object> item = new LinkedHashMap<>();
        item.put("id", id);
        item.put("documentId", info == null ? null : info.documentId());
        item.put("sourceKey", info == null ? null : info.sourceKey());
        item.put("parentId", info == null ? null : info.parentId());
        item.put("parentSourceKey", info == null ? null : info.parentSourceKey());
        item.put("searchable", info != null && info.searchable());
        return item;
    }

    private Map<String, Object> timings(long toSystemNanos, long totalNanos, JsonNode turn, JsonNode retrieval) {
        Map<String, Object> timings = new LinkedHashMap<>();
        timings.put("toSystemMs", toSystemNanos / 1_000_000);
        timings.put("totalRunMs", totalNanos / 1_000_000);
        if (turn != null) {
            long prepare = turn.path("totalMillis").asLong();
            long decision = turn.path("decision").path("elapsedMillis").asLong();
            long retrievalTotal = retrieval == null ? 0 : retrieval.path("totalMillis").asLong();
            long retrievalRoutes = retrieval == null ? 0 : retrieval.path("retrievalMillis").asLong();
            long rerank = retrieval == null ? 0 : retrieval.path("rerankMillis").asLong();
            timings.put("prepareTotalMs", prepare);
            timings.put("decisionMs", decision);
            timings.put("retrievalTotalMs", retrievalTotal);
            timings.put("retrievalRoutesMs", retrievalRoutes);
            timings.put("rerankMs", rerank);
            timings.put("otherPrepareMs", Math.max(0, prepare - decision - retrievalTotal));
            timings.put("renderAndQueueMs", Math.max(0, toSystemNanos / 1_000_000 - prepare));
        }
        return timings;
    }

    private Map<String, Object> systemEvidence(Prompt prompt, Question question, List<Long> renderedIds,
                                               Map<String, ChunkInfo> chunks, int promptCalls) {
        Map<String, Object> evidence = new LinkedHashMap<>();
        if (prompt == null) {
            evidence.put("captured", false);
            return evidence;
        }
        String system = prompt.getSystemMessage() == null ? "" : prompt.getSystemMessage().getText();
        StringBuilder allText = new StringBuilder();
        List<String> userMessages = new ArrayList<>();
        for (Message message : prompt.getInstructions()) {
            String text = message.getText();
            if (message instanceof UserMessage) {
                userMessages.add(text == null ? "" : text);
            }
            if (text != null) {
                allText.append(text).append('\n');
            }
        }
        evidence.put("captured", true);
        evidence.put("promptCalls", promptCalls);
        evidence.put("systemHash", sha256(system));
        evidence.put("systemChars", system.length());
        evidence.put("systemTokens", TokenEstimator.estimate(system));
        evidence.put("containsTemplateHeader", system.contains("【领域知识使用说明】")
                || system.contains("【领域知识提示】"));
        evidence.put("containsDomainBody", system.contains("【领域知识】"));
        evidence.put("userMessagesCount", userMessages.size());
        long currentCount = userMessages.stream().filter(text -> text.contains(question.query())).count();
        evidence.put("currentQueryUserMessageCount", currentCount);
        evidence.put("currentQueryInSystem", system.contains(question.query()));
        if (!question.history().isEmpty()) {
            boolean allHistory = true;
            for (Message message : question.history()) {
                String text = message.getText();
                if (text != null && !text.isBlank() && !allText.toString().contains(text)) {
                    allHistory = false;
                }
            }
            evidence.put("historyPresentInPrompt", allHistory);
        } else {
            evidence.put("historyPresentInPrompt", true);
        }
        List<Long> contentPresent = new ArrayList<>();
        for (Long id : renderedIds) {
            ChunkInfo info = chunks.get(String.valueOf(id));
            if (info != null && !info.content().isBlank() && system.contains(info.content().strip())) {
                contentPresent.add(id);
            }
        }
        evidence.put("renderedContentFoundInSystemCount", contentPresent.size());
        evidence.put("renderedCount", renderedIds.size());
        return evidence;
    }

    private List<Long> longList(JsonNode array) {
        List<Long> result = new ArrayList<>();
        if (array != null && array.isArray()) {
            for (JsonNode node : array) {
                result.add(node.asLong());
            }
        }
        return result;
    }

    private List<Question> readQuestions(Path file) throws Exception {
        List<Question> result = new ArrayList<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            if (line.isBlank()) {
                continue;
            }
            JsonNode node = MAPPER.readTree(line);
            List<Message> history = new ArrayList<>();
            for (JsonNode item : node.path("history")) {
                String role = item.path("role").asText();
                String content = item.path("content").asText();
                if ("user".equals(role)) {
                    history.add(new UserMessage(content));
                } else if ("assistant".equals(role)) {
                    history.add(new AssistantMessage(content));
                }
            }
            result.add(new Question(node.path("id").asText(), node.path("query").asText(), List.copyOf(history)));
        }
        return result;
    }

    private Map<String, ChunkInfo> loadChunks(String url, String user, String password) throws Exception {
        Map<String, ChunkInfo> chunks = new LinkedHashMap<>();
        Map<Long, String> sourceByDoc = new LinkedHashMap<>();
        try (Connection connection = DriverManager.getConnection(url, user, password)) {
            try (PreparedStatement ps = connection.prepareStatement("SELECT id, source_key FROM ai_domain_document");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    sourceByDoc.put(rs.getLong("id"), rs.getString("source_key"));
                }
            }
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT id, document_id, parent_id, title, section_path, content, content_hash, token_count, "
                            + "searchable FROM ai_domain_chunk");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    long id = rs.getLong("id");
                    long documentId = rs.getLong("document_id");
                    Long parentId = rs.getObject("parent_id") == null ? null : rs.getLong("parent_id");
                    chunks.put(String.valueOf(id), new ChunkInfo(id, documentId, sourceByDoc.get(documentId), parentId,
                            parentId == null ? null : sourceByDoc.get(documentId), rs.getString("title"),
                            rs.getString("section_path"), rs.getString("content"), rs.getString("content_hash"),
                            rs.getInt("token_count"), rs.getInt("searchable") == 1));
                }
            }
            Map<Long, Long> docByChunk = new LinkedHashMap<>();
            for (ChunkInfo info : chunks.values()) {
                docByChunk.put(info.id(), info.documentId());
            }
            // parent source key is same document by schema contract
            for (Map.Entry<String, ChunkInfo> entry : chunks.entrySet()) {
                ChunkInfo info = entry.getValue();
                if (info.parentId() != null) {
                    ChunkInfo parent = chunks.get(String.valueOf(info.parentId()));
                    if (parent != null && !parent.sourceKey().equals(info.parentSourceKey())) {
                        chunks.put(entry.getKey(), new ChunkInfo(info.id(), info.documentId(), info.sourceKey(),
                                info.parentId(), parent.sourceKey(), info.title(), info.sectionPath(), info.content(),
                                info.contentHash(), info.tokenCount(), info.searchable()));
                    }
                }
            }
        }
        return chunks;
    }

    private Map<String, Object> loadBaseline(String url, String user, String password, Path questionFile,
                                            int questionCount) throws Exception {
        Map<String, Object> baseline = new LinkedHashMap<>();
        baseline.put("startedAt", Instant.now().toString());
        baseline.put("questionFile", "docs/testing/domain-rag-v2/questions.jsonl");
        baseline.put("questionFileSha256",
                HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(questionFile))));
        baseline.put("selectedQuestionCount", questionCount);
        baseline.put("referenceLoadedByProcess", false);
        baseline.put("head", git("rev-parse", "HEAD"));
        baseline.put("gitStatusBefore", git("status", "--short"));
        baseline.put("javaVersion", System.getProperty("java.version"));
        baseline.put("workingDirectory", Path.of("").toAbsolutePath().toString());
        try (Connection connection = DriverManager.getConnection(url, user, password)) {
            try (Statement statement = connection.createStatement()) {
                try (ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM ai_domain_document")) {
                    rs.next();
                    baseline.put("devDocumentCount", rs.getInt(1));
                }
                try (ResultSet rs = statement.executeQuery("SELECT COUNT(*) FROM ai_domain_chunk")) {
                    rs.next();
                    baseline.put("devChunkCount", rs.getInt(1));
                }
                try (ResultSet rs = statement.executeQuery(
                        "SELECT COUNT(*) FROM ai_domain_chunk WHERE searchable = 1")) {
                    rs.next();
                    baseline.put("devSearchableChunkCount", rs.getInt(1));
                }
                try (ResultSet rs = statement.executeQuery(
                        "SELECT COUNT(*) FROM ai_domain_chunk WHERE searchable = 0")) {
                    rs.next();
                    baseline.put("devParentChunkCount", rs.getInt(1));
                }
            }
        }
        String esPassword = System.getenv("ERP_SEARCH_ES_PASSWORD");
        if (esPassword != null && !esPassword.isBlank()) {
            SearchProperties searchProperties = new SearchProperties("http://127.0.0.1:9200", "elastic", esPassword,
                    3000, 10000, 10, 50, 20, List.of(ALIAS), Map.of(ALIAS, FIELDS));
            SearchConfiguration searchConfiguration = new SearchConfiguration();
            Rest5Client rest5 = searchConfiguration.searchRest5Client(searchProperties);
            Rest5ClientTransport transport = searchConfiguration.searchTransport(rest5);
            try {
                ElasticsearchClient client = searchConfiguration.elasticsearchClient(transport);
                SearchIndexService indices = searchConfiguration.searchIndexService(client, rest5, MAPPER);
                baseline.put("esAlias", ALIAS);
                baseline.put("esAliasIndices", indices.aliasIndices(ALIAS));
                baseline.put("esDocumentCount", indices.count(ALIAS));
            } finally {
                transport.close();
                rest5.close();
            }
        }
        return baseline;
    }

    private ObjectNode retrievalConfig(AiDomainKnowledgeProperties p) {
        ObjectNode node = MAPPER.createObjectNode();
        node.put("indexName", p.indexName());
        node.put("embeddingModel", p.embedding().model());
        node.put("embeddingDimensions", p.embedding().dimensions());
        node.put("embeddingBatchSize", p.embedding().batchSize());
        node.put("chunkPolicy", p.chunking().policy());
        node.put("queryHistoryTurns", p.query().historyTurns());
        node.put("queryHistoryTokens", p.query().historyTokens());
        node.put("queryTopicTokens", p.query().topicTokens());
        node.put("topKPerRoute", p.retrieval().topKPerRoute());
        node.put("numCandidates", p.retrieval().numCandidates());
        node.put("retrievalTimeoutMs", p.retrieval().timeoutMs());
        ObjectNode fusion = node.putObject("fusion");
        fusion.put("k", p.fusion().k());
        fusion.put("rawBm25", p.fusion().rawBm25());
        fusion.put("rawVector", p.fusion().rawVector());
        fusion.put("rewriteBm25", p.fusion().rewriteBm25());
        fusion.put("rewriteVector", p.fusion().rewriteVector());
        fusion.put("retrievalWeight", p.fusion().retrievalWeight());
        fusion.put("threshold", p.fusion().threshold());
        ObjectNode llm = node.putObject("llm");
        llm.put("model", p.llm().model());
        llm.put("context", p.llm().context());
        llm.put("think", p.llm().think());
        llm.put("temperature", p.llm().temperature());
        llm.put("numPredict", p.llm().numPredict());
        ObjectNode rerank = node.putObject("rerank");
        rerank.put("candidateLimit", p.rerank().candidateLimit());
        rerank.put("inputBudget", p.rerank().inputBudget());
        rerank.put("outputReserve", p.rerank().outputReserve());
        rerank.put("margin", p.rerank().margin());
        rerank.put("retry", p.rerank().retry());
        node.put("parentCoverageThreshold", p.parent().coverageThreshold());
        node.put("shortParentTokens", p.parent().shortParentTokens());
        node.put("contextMaxTokens", p.context().maxTokens());
        node.put("contextOverflowTokens", p.context().overflowTokens());
        node.put("toolMaxTokens", p.context().toolMaxTokens());
        return node;
    }

    private Map<String, Object> ollamaTags() {
        try {
            java.net.http.HttpClient client = java.net.http.HttpClient.newHttpClient();
            java.net.http.HttpRequest request = java.net.http.HttpRequest.newBuilder(
                    java.net.URI.create("http://127.0.0.1:11434/api/tags"))
                    .timeout(Duration.ofSeconds(5)).GET().build();
            String body = client.send(request, java.net.http.HttpResponse.BodyHandlers.ofString()).body();
            JsonNode root = MAPPER.readTree(body);
            List<String> names = new ArrayList<>();
            for (JsonNode model : root.path("models")) {
                String name = model.path("name").asText();
                if (name.contains("qwen3")) {
                    names.add(name + " (" + model.path("details").path("parameter_size").asText() + ")");
                }
            }
            Map<String, Object> tags = new LinkedHashMap<>();
            tags.put("availableQwenModels", names);
            return tags;
        } catch (Exception error) {
            return Map.of("error", safeMessage(error));
        }
    }

    private String git(String... args) {
        try {
            List<String> command = new ArrayList<>();
            command.add("git");
            command.addAll(List.of(args));
            Process process = new ProcessBuilder(command).directory(locateRepoRoot().toFile()).redirectErrorStream(true).start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).strip();
            process.waitFor();
            return output;
        } catch (Exception error) {
            return "git error: " + safeMessage(error);
        }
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
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception error) {
            return "";
        }
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName()
                : message.length() > 300 ? message.substring(0, 300) : message;
    }

    private static final class WriteResultWriter implements AutoCloseable {
        private final java.io.BufferedWriter writer;

        private WriteResultWriter(Path path) throws Exception {
            this.writer = Files.newBufferedWriter(path, StandardCharsets.UTF_8);
        }

        private void write(Map<String, Object> record) throws Exception {
            writer.write(MAPPER.writeValueAsString(record));
            writer.newLine();
            writer.flush();
        }

        @Override
        public void close() throws Exception {
            writer.close();
        }
    }
}
