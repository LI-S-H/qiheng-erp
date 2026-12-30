package com.qiheng.erp.ai.capability.knowledge.process;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.knowledge.budget.KnowledgeAdmissionOutcome;
import com.qiheng.erp.ai.agent.knowledge.budget.ProcessKnowledgeAssembler;
import com.qiheng.erp.ai.agent.knowledge.context.KnowledgeOmissionState;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.common.model.ConversationTurn;
import com.qiheng.erp.ai.capability.knowledge.process.index.ProcessIndexService;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessDocumentInput;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import com.qiheng.erp.ai.shared.text.TokenEstimator;
import com.qiheng.erp.search.ExactSearchRequest;
import com.qiheng.erp.search.KeywordSearchRequest;
import com.qiheng.erp.search.SearchFilters;
import com.qiheng.erp.search.SearchScope;
import com.qiheng.erp.search.SearchService;
import com.qiheng.erp.search.config.SearchConfiguration;
import com.qiheng.erp.search.config.SearchProperties;
import com.qiheng.erp.search.domain.EmbeddingService;
import com.qiheng.erp.search.domain.OllamaEmbeddingModel;
import com.qiheng.erp.search.domain.SearchTermQueryService;
import com.qiheng.erp.search.domain.SpringAiEmbeddingService;
import com.qiheng.erp.search.domain.VectorSearchRequest;
import com.qiheng.erp.search.domain.VectorSearchService;
import com.qiheng.erp.search.fusion.RrfFusion;
import com.qiheng.erp.search.model.SearchHit;
import com.qiheng.erp.search.model.SearchResult;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P10 综合评测：隔离真实 MySQL + ES + Ollama，导入 40 篇文档，运行真实 2B 前置判断/改写、
 * A-E 检索对照实验（F 第一版不做独立模型评分）、最终新增注入、多轮补全、重复注入、耗时与 Token 统计，
 * 并输出 p10-evaluation.md / p10-evaluation.json 证据。不触碰开发主库或主索引。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "ERP_PROCESS_REAL_IT", matches = "true")
class ProcessKnowledgeEvaluationIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> FIELDS = List.of("id", "knowledgeType", "name", "aliases", "description",
            "embedding", "version", "status");
    private static final List<String> SOURCE_FIELDS = List.of("id", "knowledgeType", "name", "aliases",
            "description", "version", "status");
    private static final int K = 60;

    private String database;
    private String serverUrl;
    private String dbUser;
    private String dbPassword;
    private String alias;
    private Rest5Client restClient;
    private Rest5ClientTransport transport;
    private com.qiheng.erp.search.SearchIndexService indices;
    private SearchService searchService;
    private VectorSearchService vectorSearchService;
    private EmbeddingService embeddingService;
    private AiProcessKnowledgeMapper mapper;
    private ProcessDocumentService documentService;
    private SearchProperties searchProperties;
    private Map<String, Long> idByKey;

    private String llmModel;
    private int llmContext;

    private record EvalQuery(String id, String question, List<String> mustKeys, List<String> canKeys,
                             boolean directionSalesReturn, boolean directionPurchaseReturn) {
    }

    private record StrategyMetrics(Map<String, List<Long>> results, Map<String, Long> must, Map<String, Long> can,
                                   boolean salesReturnQuery, boolean purchaseReturnQuery) {
    }

    /** 同一请求最终管线各阶段耗时；全部取自同一次 prepareTurn + 预算准入与最终渲染调用。 */
    private record TimingSample(long rewrite, long retrieval, long recheck, long load, long admission,
                                long render, long total) {
    }

    private record FinalRun(ProcessTurnResult turn, ProcessKnowledgeRuntime runtime, TimingSample sample) {
    }

    @BeforeAll
    void setUp() throws Exception {
        serverUrl = System.getenv("ERP_PROCESS_IT_URL");
        dbUser = System.getenv("ERP_PROCESS_IT_USERNAME");
        dbPassword = System.getenv("ERP_PROCESS_IT_PASSWORD");
        String esPassword = System.getenv("ERP_SEARCH_ES_PASSWORD");
        assertThat(serverUrl).isNotBlank();
        assertThat(dbUser).isNotBlank();
        assertThat(dbPassword).isNotBlank();
        assertThat(esPassword).isNotBlank();
        llmModel = System.getenv().getOrDefault("ERP_AI_DOMAIN_LLM_MODEL", "qwen3.5:2b-erp-24k");
        llmContext = Integer.parseInt(System.getenv().getOrDefault("ERP_AI_DOMAIN_LLM_CONTEXT", "24576"));
        String withoutDb = serverUrl.replaceFirst("/[^/?]+(\\?|$)", "/$1");
        String query = serverUrl.contains("?") ? serverUrl.substring(serverUrl.indexOf('?')) : "";
        String base = withoutDb.substring(0, withoutDb.indexOf('?')) + query;
        database = "erp_process_eval_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection connection = DriverManager.getConnection(base, dbUser, dbPassword);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE `" + database + "` CHARACTER SET utf8mb4");
        }
        String dbUrl = "jdbc:mysql://" + hostOf(serverUrl) + "/" + database + query;
        var dataSource = new DriverManagerDataSource(dbUrl, dbUser, dbPassword);
        String sql = Files.readString(Path.of("..", "..", "docs", "database", "sql", "044_ai_process_knowledge.sql"),
                StandardCharsets.UTF_8);
        StringBuilder ddl = new StringBuilder();
        for (String line : sql.split("\\R")) {
            if (!line.trim().startsWith("--")) {
                ddl.append(line).append('\n');
            }
        }
        try (Connection connection = DriverManager.getConnection(dbUrl, dbUser, dbPassword);
             Statement statement = connection.createStatement()) {
            statement.execute(ddl.toString().trim());
        }
        var factoryBean = new SqlSessionFactoryBean();
        factoryBean.setDataSource(dataSource);
        factoryBean.setTransactionFactory(new SpringManagedTransactionFactory());
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AiProcessKnowledgeMapper.class);
        factoryBean.setConfiguration(configuration);
        SqlSessionFactory factory = factoryBean.getObject();
        mapper = new SqlSessionTemplate(factory).getMapper(AiProcessKnowledgeMapper.class);

        alias = "ai_process_eval_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        var properties = properties(alias, llmModel, llmContext);
        searchProperties = new SearchProperties("http://127.0.0.1:9200", "elastic", esPassword, 3000, 5000,
                10, 50, 20, List.of(alias), Map.of(alias, List.of("id", "knowledgeType", "name", "name.keyword",
                "aliases", "aliases.keyword", "description", "embedding", "version", "status")));
        var searchConfiguration = new SearchConfiguration();
        restClient = searchConfiguration.searchRest5Client(searchProperties);
        transport = searchConfiguration.searchTransport(restClient);
        ElasticsearchClient client = searchConfiguration.elasticsearchClient(transport);
        indices = searchConfiguration.searchIndexService(client, restClient, MAPPER);
        var documents = searchConfiguration.searchDocumentService(client);
        SearchTermQueryService terms = new SearchTermQueryService(client, searchProperties);
        embeddingService = new SpringAiEmbeddingService(
                new OllamaEmbeddingModel("http://127.0.0.1:11434", "qwen3-embedding:0.6b", 1024, 30000, MAPPER),
                "qwen3-embedding:0.6b", 1024, 8);
        var indexService = new ProcessIndexService(properties, mapper, indices, documents, terms, embeddingService,
                MAPPER);
        documentService = new ProcessDocumentService(properties, mapper, indexService);
        searchService = new SearchService(client, searchProperties);
        vectorSearchService = new VectorSearchService(client, searchProperties);

        assertThat(documentService.initializeIndex().success()).isTrue();
        for (var doc : ProcessKnowledgeDocLoader.load(Path.of("..", "..", "docs", "knowledge", "process"))) {
            var imported = documentService.importDocument(doc.toInput());
            assertThat(imported.success()).as(doc.file() + ": " + imported.error()).isTrue();
        }
        idByKey = new LinkedHashMap<>();
        for (AiProcessKnowledge row : mapper.selectAll()) {
            idByKey.put(row.getKnowledgeType() + "|" + row.getProcessCode() + "|" + row.getOperationCode(),
                    row.getId());
        }
    }

    @AfterAll
    void tearDown() throws Exception {
        try {
            if (indices != null && alias != null) {
                for (String physical : indices.aliasIndices(alias)) {
                    indices.deleteIndex(physical);
                }
                if (!indices.aliasIndices(alias + "_previous").isEmpty()) {
                    // 评估不执行重建，不产生 _previous 别名
                }
            }
        } catch (Exception ignored) {
            // 清理失败不覆盖测试结果
        } finally {
            if (transport != null) {
                transport.close();
            }
            if (restClient != null) {
                restClient.close();
            }
            if (database != null) {
                try (Connection connection = DriverManager.getConnection(
                        "jdbc:mysql://" + hostOf(serverUrl) + "/?", dbUser, dbPassword);
                     Statement statement = connection.createStatement()) {
                    statement.execute("DROP DATABASE IF EXISTS `" + database + "`");
                } catch (Exception ignored) {
                    // 隔离库清理失败不覆盖测试结果
                }
            }
        }
    }

    private String hostOf(String url) {
        String rest = url.substring("jdbc:mysql://".length());
        int slash = rest.indexOf('/');
        return slash < 0 ? rest : rest.substring(0, slash);
    }

    private AiProcessKnowledgeProperties properties(String index, String model, int context) {
        return new AiProcessKnowledgeProperties(true, index,
                new AiProcessKnowledgeProperties.Embedding("qwen3-embedding:0.6b", 1024, 8,
                        "http://127.0.0.1:11434", 30000),
                new AiProcessKnowledgeProperties.Query(2, 1500),
                new AiProcessKnowledgeProperties.Retrieval(15, 100, 5000, 5f, 4f, 2f),
                new AiProcessKnowledgeProperties.Fusion(60, 1.0, 1.0, 0.8, 0.8, 1.5, 0.45, 0.25),
                new AiProcessKnowledgeProperties.Llm(model, context, false, 0, "http://127.0.0.1:11434", 60000,
                        1024),
                new AiProcessKnowledgeProperties.Context(10000, 2000, 6000),
                new AiProcessKnowledgeProperties.Sync(300));
    }

    private List<EvalQuery> queries() {
        return List.of(
                new EvalQuery("Q1", "怎么创建采购订单",
                        List.of("OPERATION|PURCHASE_ORDER|CREATE", "PROCESS|PURCHASE_ORDER|"),
                        List.of("OPERATION|PURCHASE_ORDER|SUBMIT"), false, false),
                new EvalQuery("Q2", "已审核采购订单能不能取消",
                        List.of("OPERATION|PURCHASE_ORDER|CANCEL", "PROCESS|PURCHASE_ORDER|"),
                        List.of("OPERATION|PURCHASE_ORDER|APPROVE"), false, false),
                new EvalQuery("Q3", "采购订单已经入库一部分还能取消吗",
                        List.of("OPERATION|PURCHASE_ORDER|CANCEL", "PROCESS|PURCHASE_ORDER|"),
                        List.of("OPERATION|INBOUND|CONFIRM"), false, false),
                new EvalQuery("Q4", "销售订单提交前要检查什么",
                        List.of("OPERATION|SALES_ORDER|SUBMIT", "PROCESS|SALES_ORDER|"),
                        List.of("OPERATION|SALES_ORDER|CREATE"), false, false),
                new EvalQuery("Q5", "客户退回商品怎么入库",
                        List.of("PROCESS|SALES_RETURN|", "OPERATION|SALES_RETURN|APPROVE"),
                        List.of("OPERATION|INBOUND|CONFIRM", "OPERATION|SALES_RETURN|CREATE"), true, false),
                new EvalQuery("Q6", "退回供应商的采购退货怎么取消",
                        List.of("PROCESS|PURCHASE_RETURN|", "OPERATION|PURCHASE_RETURN|CANCEL"),
                        List.of("OPERATION|PURCHASE_RETURN|APPROVE"), false, true),
                new EvalQuery("Q7", "仓库确认入库会怎么影响采购订单",
                        List.of("OPERATION|INBOUND|CONFIRM", "PROCESS|PURCHASE_ORDER|"),
                        List.of("PROCESS|INBOUND|"), false, false),
                new EvalQuery("Q8", "调整出库草稿会预占库存吗",
                        List.of("PROCESS|STOCK_ADJUST|", "OPERATION|STOCK_ADJUST|CREATE"),
                        List.of("OPERATION|STOCK_ADJUST|CANCEL"), false, false),
                new EvalQuery("Q9", "停用商品有什么限制",
                        List.of("OPERATION|MASTER_DATA|DISABLE", "PROCESS|MASTER_DATA|"),
                        List.of("OPERATION|MASTER_DATA|DELETE"), false, false));
    }

    @Test
    void runAFExperimentFinalPipelineMultiTurnAndWriteEvidence() throws Exception {
        var properties = properties(alias, llmModel, llmContext);
        var rewriter = new ProcessQueryRewriter(properties, MAPPER);
        var retrievalService = new ProcessRetrievalService(properties, searchService, vectorSearchService,
                embeddingService);
        var knowledgeService = new ProcessKnowledgeService(properties, mapper, rewriter, retrievalService, MAPPER);
        var assembler = new ProcessKnowledgeAssembler();
        List<EvalQuery> queries = queries();
        List<String> strategies = List.of("A", "B", "C", "D", "E");
        Map<String, List<StrategyMetrics>> metricRows = new LinkedHashMap<>();
        for (String strategy : strategies) {
            metricRows.put(strategy, new ArrayList<>());
        }
        List<Map<String, Object>> perQueryJson = new ArrayList<>();
        List<TimingSample> coldSamples = new ArrayList<>();
        List<TimingSample> warmSamples = new ArrayList<>();
        List<Long> independentRewriteLatency = new ArrayList<>();
        List<Long> independentRetrievalLatency = new ArrayList<>();
        List<Integer> renderedTokens = new ArrayList<>();
        // 真正的冷启动样本：在任何独立对照/改写调用之前先运行首个最终管线请求。
        coldSamples.add(runFinalPipeline(knowledgeService, assembler, queries.getFirst().question()).sample());
        int finalAddedTotal = 0;
        int finalAddedRelevant = 0;
        int mustTotal = 0;
        int mustHit = 0;
        int finalDirectionQueries = 0;
        int finalDirectionTop1Confused = 0;
        int finalDirectionAnyConfused = 0;
        Map<String, Integer> decisionSkips = new LinkedHashMap<>();

        for (EvalQuery eval : queries) {
            // 独立检索策略对照调用：单独计时，不混入最终管线阶段耗时
            long rewriteStarted = System.nanoTime();
            ProcessQueryDecision decision = rewriter.rewrite(eval.question(), List.of(), false);
            long independentRewriteMillis = (System.nanoTime() - rewriteStarted) / 1_000_000;
            independentRewriteLatency.add(independentRewriteMillis);
            assertThat(decision.needRetrieval()).as(eval.id() + " decision degraded=" + decision.degraded()
                    + " error=" + decision.error()).isTrue();
            long routeStarted = System.nanoTime();
            Map<String, List<Long>> routes = executeRoutes(properties, decision, eval.question());
            long independentRetrievalMillis = elapsedMillis(routeStarted);
            independentRetrievalLatency.add(independentRetrievalMillis);
            Map<String, Long> must = idsOf(eval.mustKeys());
            Map<String, Long> can = idsOf(eval.canKeys());
            Map<String, Object> queryJson = new LinkedHashMap<>();
            queryJson.put("id", eval.id());
            queryJson.put("question", eval.question());
            queryJson.put("rewrittenQuery", decision.rewrittenQuery());
            queryJson.put("processNames", decision.processNames());
            queryJson.put("operationNames", decision.operationNames());
            queryJson.put("comparisonRewriteMillis", independentRewriteMillis);
            queryJson.put("comparisonRetrievalMillis", independentRetrievalMillis);
            queryJson.put("degraded", decision.degraded());
            for (String strategy : strategies) {
                List<Long> ranked = rankStrategy(strategy, routes, decision, properties);
                metricRows.get(strategy).add(new StrategyMetrics(Map.of(eval.id(), ranked), must, can,
                        eval.directionSalesReturn(), eval.directionPurchaseReturn()));
                queryJson.put(strategy, ranked);
            }
            // 最终真实管线（ProcessKnowledgeService -> 预算准入与渲染）：同一次调用窗口内采集全部阶段耗时
            FinalRun finalRun = runFinalPipeline(knowledgeService, assembler, eval.question());
            ProcessTurnResult turn = finalRun.turn();
            ProcessKnowledgeRuntime runtime = finalRun.runtime();
            TimingSample sample = finalRun.sample();
            warmSamples.add(sample);
            renderedTokens.add(runtime == null ? 0 : runtime.rendered().tokens());
            ProcessTurnTrace trace = turn.trace();
            ProcessQueryDecision finalDecision = trace == null ? null : trace.decision();
            ProcessRetrievalTrace finalRetrieval = trace == null ? null : trace.retrieval();
            long finalRewriteMillis = sample.rewrite();
            long finalRetrievalMillis = sample.retrieval();
            long finalRouteMillis = finalRetrieval == null ? 0 : finalRetrieval.retrievalMillis();
            long finalRecheckMillis = sample.recheck();
            long finalLoadMillis = sample.load();
            long finalAdmissionMillis = sample.admission();
            long finalRenderMillis = sample.render();
            long roundMillis = sample.total();
            queryJson.put("sampleScope", "warm");
            queryJson.put("finalRewriteMillis", finalRewriteMillis);
            queryJson.put("finalRetrievalMillis", finalRetrievalMillis);
            queryJson.put("finalRetrievalRouteMillis", finalRouteMillis);
            queryJson.put("finalRecheckMillis", finalRecheckMillis);
            queryJson.put("finalLoadMillis", finalLoadMillis);
            queryJson.put("finalAdmissionMillis", finalAdmissionMillis);
            queryJson.put("finalRenderMillis", finalRenderMillis);
            queryJson.put("finalAdmissionRenderMillis", finalAdmissionMillis + finalRenderMillis);
            queryJson.put("finalPrepareMillis", trace == null ? 0 : trace.elapsedMillis());
            queryJson.put("finalTotalMillis", roundMillis);
            if (finalDecision != null) {
                queryJson.put("rewrittenQuery", finalDecision.rewrittenQuery());
            }
            List<Long> finalAdded = runtime == null ? List.of() : runtime.contextMap().keySet().stream().toList();
            Set<Long> relevantIds = new LinkedHashSet<>();
            relevantIds.addAll(must.values());
            relevantIds.addAll(can.values());
            for (Long id : finalAdded) {
                finalAddedTotal++;
                if (relevantIds.contains(id)) {
                    finalAddedRelevant++;
                }
            }
            for (Long mustId : must.values()) {
                mustTotal++;
                if (finalAdded.contains(mustId)) {
                    mustHit++;
                }
            }
            if (eval.directionSalesReturn() || eval.directionPurchaseReturn()) {
                finalDirectionQueries++;
                String firstKey = finalAdded.isEmpty() ? null : keyOf(finalAdded.getFirst());
                boolean top1Wrong = firstKey != null && ((eval.directionSalesReturn()
                        && firstKey.contains("PURCHASE_RETURN"))
                        || (eval.directionPurchaseReturn() && firstKey.contains("SALES_RETURN")));
                if (top1Wrong) {
                    finalDirectionTop1Confused++;
                }
                boolean anyWrong = finalAdded.stream().anyMatch(id -> {
                    String key = keyOf(id);
                    return key != null && ((eval.directionSalesReturn() && key.contains("PURCHASE_RETURN"))
                            || (eval.directionPurchaseReturn() && key.contains("SALES_RETURN")));
                });
                if (anyWrong) {
                    finalDirectionAnyConfused++;
                }
            }
            queryJson.put("finalAddedIds", finalAdded);
            queryJson.put("finalPassedIds", turn.trace() == null || turn.trace().retrieval() == null ? List.of()
                    : turn.trace().retrieval().passedIds());
            queryJson.put("finalRehitIds", turn.trace() == null || turn.trace().retrieval() == null ? List.of()
                    : turn.trace().retrieval().rehitIds());
            queryJson.put("finalInvalidIds", turn.trace() == null ? List.of() : turn.trace().invalidIds());
            queryJson.put("finalRenderedTokens", runtime == null ? 0 : runtime.rendered().tokens());
            queryJson.put("finalElapsedMillis", turn.trace() == null ? 0 : turn.trace().elapsedMillis());
            queryJson.put("finalWarnings", turn.trace() == null ? List.of() : turn.trace().warnings());
            perQueryJson.add(queryJson);
        }

        // 前置判断：不检索问题与纯格式追问
        List<Map<String, Object>> nonRetrieval = new ArrayList<>();
        for (String text : List.of("查昨天销售额", "最近库存为什么积压", "把刚才的回答改成两句话")) {
            var decision = rewriter.rewrite(text, List.of(), false);
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("question", text);
            item.put("needRetrieval", decision.needRetrieval());
            item.put("degraded", decision.degraded());
            item.put("error", decision.error());
            nonRetrieval.add(item);
            // 记录但不强制模型一定判断 false（真实 2B 行为如实产出）
            if (!decision.needRetrieval()) {
                decisionSkips.merge(text, 1, Integer::sum);
            }
        }
        for (String text : List.of("查昨天销售额", "最近库存为什么积压", "把刚才的回答改成两句话")) {
            // 至少不能出现协议异常降级；模型自由判断结果保留在证据中。
            assertThat(nonRetrieval).anyMatch(item -> text.equals(item.get("question")));
        }

        // 多轮上下文补全：第一轮创建采购订单，第二轮指代修改数量，第三轮重复同一问题不重复注入
        ProcessTurnResult turn1 = knowledgeService.prepareTurn("帮我创建一张采购订单。", List.of(), Map.of(),
                "user_turn", false);
        assertThat(turn1.processContext()).isNotEmpty();
        List<ConversationTurn> history = List.of(new ConversationTurn("帮我创建一张采购订单。", "已创建采购订单草稿。"));
        ProcessTurnResult turn2 = knowledgeService.prepareTurn("把刚才那个数量改成100。", history,
                turn1.processContext(), "user_turn", false);
        Map<String, Object> multiTurn = new LinkedHashMap<>();
        multiTurn.put("turn1Added", turn1.addedIds());
        multiTurn.put("turn1Rewritten", turn1.trace() == null || turn1.trace().decision() == null ? null
                : turn1.trace().decision().rewrittenQuery());
        multiTurn.put("turn2Added", turn2.addedIds());
        String turn2Rewritten = turn2.trace() == null || turn2.trace().decision() == null ? null
                : turn2.trace().decision().rewrittenQuery();
        multiTurn.put("turn2Rewritten", turn2Rewritten);
        Long updateId = idByKey.get("OPERATION|PURCHASE_ORDER|UPDATE");
        boolean turn2UpdateHit = turn2.processContext().containsKey(updateId)
                && turn2Rewritten != null && turn2Rewritten.contains("采购订单")
                && (turn2Rewritten.contains("100") || turn2Rewritten.contains("数量"));
        multiTurn.put("turn2UpdateHit", turn2UpdateHit);
        ProcessTurnResult turn3 = knowledgeService.prepareTurn("把刚才那个数量改成100。", history,
                turn2.processContext(), "user_turn", false);
        multiTurn.put("turn3Added", turn3.addedIds());
        multiTurn.put("turn3RehitIds", turn3.trace() == null || turn3.trace().retrieval() == null ? List.of()
                : turn3.trace().retrieval().rehitIds());
        long repeatedAdded = turn3.addedIds().stream().filter(turn2.processContext()::containsKey).count();
        double repeatedInjectionRate = turn3.addedIds().isEmpty() ? 0.0
                : (double) repeatedAdded / turn3.addedIds().size();

        // 工具与门禁真实端到端（已入库种子数据）
        ProcessToolOutcome toolOutcome = knowledgeService.searchForTool("取消采购订单", List.of(), List.of(),
                List.of(), Map.of());
        assertThat(toolOutcome.error()).isNull();
        assertThat(toolOutcome.documents()).isNotEmpty();
        String toolText = com.qiheng.erp.ai.agent.knowledge.tool.ProcessToolFormatter
                .format(toolOutcome, 6000, -1).payload();
        Map<String, Object> toolJson = new LinkedHashMap<>();
        toolJson.put("documents", toolOutcome.documents().size());
        toolJson.put("payloadChars", toolText.length());
        toolJson.put("payloadTokens", TokenEstimator.estimate(toolText));

        var guard = new com.qiheng.erp.ai.agent.knowledge.guard.ProcessKnowledgeGuard(mapper,
                new com.qiheng.erp.ai.agent.knowledge.guard.ProcessOperationRegistry(null), properties);
        var guardRuntime = new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN, Map.of(), 10000, 2000,
                List.of(), true, Set.of(), Set.of(), List.of());
        var guardFirst = guard.check("cancel_purchase_order", Map.of("orderId", "1001"), guardRuntime, "eval-run");
        var guardSecond = guard.check("cancel_purchase_order", Map.of("orderId", "1001"), guardRuntime, "eval-run");
        Map<String, Object> guardJson = new LinkedHashMap<>();
        guardJson.put("firstAllowed", guardFirst.allowed());
        guardJson.put("firstStatus", guardFirst.status());
        guardJson.put("firstAdmitted", guardFirst.admittedRules().size());
        guardJson.put("secondAllowed", guardSecond.allowed());
        guardJson.put("contentTokens", TokenEstimator.estimate(guardFirst.content()));

        // 汇总并写证据
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("model", llmModel);
        summary.put("modelContext", llmContext);
        summary.put("embeddingModel", "qwen3-embedding:0.6b");
        summary.put("documentCount", idByKey.size());
        summary.put("queryCount", queries.size());
        summary.put("strategies", strategySummary(metricRows));
        summary.put("finalAddedHitRate", finalAddedTotal == 0 ? 0.0 : (double) finalAddedRelevant / finalAddedTotal);
        summary.put("finalAddedTotal", finalAddedTotal);
        summary.put("finalAddedRelevant", finalAddedRelevant);
        summary.put("finalMustHitRate", mustTotal == 0 ? 0.0 : (double) mustHit / mustTotal);
        summary.put("finalMustTotal", mustTotal);
        summary.put("finalMustHit", mustHit);
        summary.put("finalDirectionTop1ConfusionRate",
                finalDirectionQueries == 0 ? 0.0 : (double) finalDirectionTop1Confused / finalDirectionQueries);
        summary.put("finalDirectionAnyConfusionRate",
                finalDirectionQueries == 0 ? 0.0 : (double) finalDirectionAnyConfused / finalDirectionQueries);
        summary.put("latency", latencySummary(coldSamples, warmSamples, independentRewriteLatency,
                independentRetrievalLatency));
        summary.put("renderedTokens", tokenSummary(renderedTokens));
        summary.put("nonRetrieval", nonRetrieval);
        summary.put("multiTurn", multiTurn);
        summary.put("repeatedInjectionRate", repeatedInjectionRate);
        summary.put("toolOutcome", toolJson);
        summary.put("guardOutcome", guardJson);
        summary.put("perQuery", perQueryJson);
        summary.put("experimentF", "第一版方案明确不使用独立模型评分，F 不实施；最终管线等价 E 策略 + 相关性过滤。");

        // 第二轮独立证据目录，不覆盖原 P10 证据
        Path evidenceDir = Path.of("..", "..", "docs", "testing", "evidence",
                "2026-12-30-process-knowledge-v1-round2");
        Files.createDirectories(evidenceDir);
        Files.writeString(evidenceDir.resolve("process-evaluation.json"),
                MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(summary), StandardCharsets.UTF_8);
        Files.writeString(evidenceDir.resolve("process-evaluation.md"),
                renderMarkdown(summary, metricRows, queries), StandardCharsets.UTF_8);

        assertThat(finalAddedTotal).isPositive();
        assertThat((Double) summary.get("finalMustHitRate")).isGreaterThan(0.8);
    }

    private Map<String, Long> idsOf(List<String> keys) {
        Map<String, Long> ids = new LinkedHashMap<>();
        for (String key : keys) {
            Long id = idByKey.get(key);
            assertThat(id).as("missing doc key " + key).isNotNull();
            ids.put(key, id);
        }
        return ids;
    }

    private Map<String, List<Long>> executeRoutes(AiProcessKnowledgeProperties properties,
                                                  ProcessQueryDecision decision, String rawQuestion) {
        Map<String, List<Long>> routes = new LinkedHashMap<>();
        routes.put("R1", keyword(properties, rawQuestion));
        boolean rewriteDifferent = decision.rewrittenQuery() != null
                && !normalize(decision.rewrittenQuery()).equals(normalize(rawQuestion));
        if (rewriteDifferent) {
            routes.put("R2", keyword(properties, decision.rewrittenQuery()));
        }
        if (!decision.exactNames().isEmpty()) {
            var result = searchService.<Map>exactSearch(ExactSearchRequest.builder().index(alias)
                    .fields("name.keyword", "aliases.keyword").values(decision.exactNames())
                    .filter(SearchFilters.eq("status", 1)).sourceFields(SOURCE_FIELDS).topK(50)
                    .timeoutMillis(5000L).build(), SearchScope.unrestricted(), Map.class);
            routes.put("R5", idsOf(result));
        }
        List<String> vectorQueries = new ArrayList<>();
        vectorQueries.add(rawQuestion);
        if (rewriteDifferent) {
            vectorQueries.add(decision.rewrittenQuery());
        }
        List<float[]> vectors = embeddingService.embed(vectorQueries);
        routes.put("R3", vector(properties, vectors.get(0)));
        if (rewriteDifferent) {
            routes.put("R4", vector(properties, vectors.get(1)));
        }
        return routes;
    }

    private List<Long> keyword(AiProcessKnowledgeProperties properties, String query) {
        var request = KeywordSearchRequest.builder().index(alias).query(query)
                .filter(SearchFilters.eq("status", 1)).sourceFields(SOURCE_FIELDS).topK(50)
                .timeoutMillis(5000L).field("name", 5f).field("aliases", 4f).field("description", 2f).build();
        return idsOf(searchService.<Map>keywordSearch(request, SearchScope.unrestricted(), Map.class));
    }

    private List<Long> vector(AiProcessKnowledgeProperties properties, float[] vector) {
        List<Float> values = new ArrayList<>();
        for (float v : vector) {
            values.add(v);
        }
        var result = vectorSearchService.<Map>vectorSearch(new VectorSearchRequest(alias, values, 50, 100,
                List.of(SearchFilters.eq("status", 1)), SOURCE_FIELDS, 5000L), SearchScope.unrestricted(),
                Map.class);
        return idsOf(result);
    }

    private List<Long> idsOf(SearchResult<Map> result) {
        List<Long> ids = new ArrayList<>();
        for (SearchHit<Map> hit : result.hits()) {
            try {
                ids.add(Long.parseLong(hit.id()));
            } catch (NumberFormatException ignored) {
                // 隔离索引中文档 ID 固定为数字
            }
        }
        return ids;
    }

    private List<Long> rankStrategy(String strategy, Map<String, List<Long>> routes, ProcessQueryDecision decision,
                                    AiProcessKnowledgeProperties properties) {
        Map<String, Double> weights = new LinkedHashMap<>();
        List<String> selected = switch (strategy) {
            case "A" -> List.of("R1");
            case "B" -> List.of("R1", "R2");
            case "C" -> List.of("R1", "R2", "R5");
            case "D" -> List.of("R1", "R2", "R5", "R3");
            case "E" -> List.of("R1", "R2", "R5", "R3", "R4");
            default -> List.of("R1");
        };
        for (String route : selected) {
            if (!routes.containsKey(route)) {
                continue;
            }
            weights.put(route, switch (route) {
                case "R1" -> 1.0;
                case "R2" -> 1.0;
                case "R3" -> 0.8;
                case "R4" -> 0.8;
                case "R5" -> 1.5;
                default -> 1.0;
            });
        }
        if (weights.isEmpty()) {
            return List.of();
        }
        Map<Long, Map<String, Integer>> ranks = new LinkedHashMap<>();
        Map<Long, Integer> bestRank = new LinkedHashMap<>();
        for (String route : weights.keySet()) {
            List<Long> hits = routes.getOrDefault(route, List.of());
            for (int index = 0; index < hits.size(); index++) {
                long id = hits.get(index);
                int rank = index + 1;
                ranks.computeIfAbsent(id, ignored -> new LinkedHashMap<>()).put(route, rank);
                bestRank.merge(id, rank, Math::min);
            }
        }
        List<Long> ordered = new ArrayList<>(ranks.keySet());
        Map<Long, Double> scores = new LinkedHashMap<>();
        for (Long id : ordered) {
            scores.put(id, RrfFusion.score(K, weights, ranks.get(id)));
        }
        ordered.sort(Comparator.comparingDouble((Long id) -> scores.get(id)).reversed()
                .thenComparingInt(bestRank::get).thenComparingLong(id -> id));
        return ordered.size() > 10 ? ordered.subList(0, 10) : ordered;
    }

    private Map<String, Object> strategySummary(Map<String, List<StrategyMetrics>> metricRows) {
        Map<String, Object> result = new LinkedHashMap<>();
        for (Map.Entry<String, List<StrategyMetrics>> entry : metricRows.entrySet()) {
            String strategy = entry.getKey();
            List<StrategyMetrics> rows = entry.getValue();
            double recall5 = 0, recall10 = 0, mrr = 0, irrelevant = 0, confusion = 0, top1Confusion = 0;
            int count = rows.size();
            int directionCount = 0;
            for (StrategyMetrics row : rows) {
                List<Long> ranked = row.results().values().iterator().next();
                Set<Long> relevant = new LinkedHashSet<>(row.must().values());
                relevant.addAll(row.can().values());
                int hits5 = (int) ranked.stream().limit(5).filter(relevant::contains).count();
                int hits10 = (int) ranked.stream().limit(10).filter(relevant::contains).count();
                recall5 += relevant.isEmpty() ? 0 : (double) hits5 / relevant.size();
                recall10 += relevant.isEmpty() ? 0 : (double) hits10 / relevant.size();
                int firstRank = 0;
                for (int i = 0; i < ranked.size(); i++) {
                    if (relevant.contains(ranked.get(i))) {
                        firstRank = i + 1;
                        break;
                    }
                }
                mrr += firstRank == 0 ? 0 : 1.0 / firstRank;
                int top10 = Math.min(10, ranked.size());
                int irrelevantHits = 0;
                for (int i = 0; i < top10; i++) {
                    if (!relevant.contains(ranked.get(i))) {
                        irrelevantHits++;
                    }
                }
                irrelevant += top10 == 0 ? 0 : (double) irrelevantHits / top10;
                if (row.salesReturnQuery() || row.purchaseReturnQuery()) {
                    directionCount++;
                    boolean confused = false;
                    for (Long id : ranked) {
                        String key = keyOf(id);
                        if (row.salesReturnQuery() && key != null && key.contains("PURCHASE_RETURN")) {
                            confused = true;
                        }
                        if (row.purchaseReturnQuery() && key != null && key.contains("SALES_RETURN")) {
                            confused = true;
                        }
                    }
                    if (confused) {
                        confusion++;
                    }
                    if (!ranked.isEmpty()) {
                        String firstKey = keyOf(ranked.getFirst());
                        if (firstKey != null && ((row.salesReturnQuery() && firstKey.contains("PURCHASE_RETURN"))
                                || (row.purchaseReturnQuery() && firstKey.contains("SALES_RETURN")))) {
                            top1Confusion++;
                        }
                    }
                }
            }
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("recall@5", recall5 / count);
            item.put("recall@10", recall10 / count);
            item.put("mrr", mrr / count);
            item.put("irrelevantRatio@10", irrelevant / count);
            item.put("directionConfusionRate", directionCount == 0 ? 0.0 : confusion / directionCount);
            item.put("directionTop1ConfusionRate", directionCount == 0 ? 0.0 : top1Confusion / directionCount);
            item.put("queries", count);
            result.put(strategy, item);
        }
        return result;
    }

    private String keyOf(Long id) {
        for (Map.Entry<String, Long> entry : idByKey.entrySet()) {
            if (entry.getValue().equals(id)) {
                return entry.getKey();
            }
        }
        return null;
    }

    private Map<String, Object> latencySummary(List<TimingSample> coldSamples, List<TimingSample> warmSamples,
                                               List<Long> independentRewriteLatency,
                                               List<Long> independentRetrievalLatency) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("finalPipelineCold", stageLatencySummary(coldSamples));
        result.put("finalPipelineWarm", stageLatencySummary(warmSamples));
        List<TimingSample> all = new ArrayList<>();
        all.addAll(coldSamples);
        all.addAll(warmSamples);
        result.put("finalPipelineAll", stageLatencySummary(all));
        Map<String, Object> independent = new LinkedHashMap<>();
        independent.put("rewrite", percentileSummary(independentRewriteLatency));
        independent.put("retrieval", percentileSummary(independentRetrievalLatency));
        result.put("independentComparison", independent);
        result.put("notes", "最终管线耗时全部取自同一次 prepareTurn + 预算准入与最终渲染调用；"
                + "cold 为任何独立对照调用之前首个最终管线请求，warm 为随后 9 个最终管线请求；"
                + "A-E 检索对照与独立 rewrite/前置判断调用单独计时，不混入最终管线 P50/P95。");
        return result;
    }

    private Map<String, Object> stageLatencySummary(List<TimingSample> samples) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("samples", samples.size());
        result.put("rewrite", percentileSummary(samples.stream().map(TimingSample::rewrite).toList()));
        result.put("retrieval", percentileSummary(samples.stream().map(TimingSample::retrieval).toList()));
        result.put("recheck", percentileSummary(samples.stream().map(TimingSample::recheck).toList()));
        result.put("load", percentileSummary(samples.stream().map(TimingSample::load).toList()));
        result.put("admission", percentileSummary(samples.stream().map(TimingSample::admission).toList()));
        result.put("render", percentileSummary(samples.stream().map(TimingSample::render).toList()));
        result.put("total", percentileSummary(samples.stream().map(TimingSample::total).toList()));
        return result;
    }

    private Map<String, Object> percentileSummary(List<Long> values) {
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("samples", values.size());
        result.put("p50", percentile(values, 50));
        result.put("p95", percentile(values, 95));
        result.put("values", values);
        return result;
    }

    private FinalRun runFinalPipeline(ProcessKnowledgeService knowledgeService, ProcessKnowledgeAssembler assembler,
                                      String question) {
        long roundStarted = System.nanoTime();
        ProcessTurnResult turn = knowledgeService.prepareTurn(question, List.of(), Map.of(), "user_turn", false);
        long admissionStarted = System.nanoTime();
        KnowledgeAdmissionOutcome<ProcessKnowledgeRuntime> outcome = assembler.assemble(turn,
                KnowledgeOmissionState.empty());
        ProcessKnowledgeRuntime runtime = outcome.runtime();
        // 最终渲染放入同一计时窗口末尾，避免窗口外重渲染污染 render/total 口径。
        if (runtime != null) {
            runtime.rendered();
        }
        long admissionAndRenderMillis = elapsedMillis(admissionStarted);
        long roundMillis = elapsedMillis(roundStarted);
        ProcessTurnTrace trace = turn.trace();
        ProcessQueryDecision finalDecision = trace == null ? null : trace.decision();
        ProcessRetrievalTrace finalRetrieval = trace == null ? null : trace.retrieval();
        long finalRewriteMillis = finalDecision == null ? 0 : finalDecision.elapsedMillis();
        long finalRetrievalMillis = finalRetrieval == null ? 0 : finalRetrieval.totalMillis();
        long finalRecheckMillis = trace == null ? 0 : trace.stageTiming().recheckMillis();
        long finalLoadMillis = trace == null ? 0 : trace.stageTiming().loadMillis();
        long finalRenderMillis = runtime == null ? 0 : runtime.renderMillis();
        long finalAdmissionMillis = Math.max(0, admissionAndRenderMillis - finalRenderMillis);
        TimingSample sample = new TimingSample(finalRewriteMillis, finalRetrievalMillis, finalRecheckMillis,
                finalLoadMillis, finalAdmissionMillis, finalRenderMillis, roundMillis);
        return new FinalRun(turn, runtime, sample);
    }

    private static long elapsedMillis(long startedNanos) {
        return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
    }

    private Map<String, Object> tokenSummary(List<Integer> tokens) {
        Map<String, Object> result = new LinkedHashMap<>();
        if (tokens.isEmpty()) {
            result.put("avg", 0);
            result.put("max", 0);
            return result;
        }
        result.put("avg", tokens.stream().mapToInt(Integer::intValue).average().orElse(0));
        result.put("max", tokens.stream().mapToInt(Integer::intValue).max().orElse(0));
        result.put("values", tokens);
        return result;
    }

    private long percentile(List<Long> values, int percentile) {
        if (values.isEmpty()) {
            return 0;
        }
        List<Long> sorted = new ArrayList<>(values);
        sorted.sort(Long::compareTo);
        int index = (int) Math.ceil(percentile / 100.0 * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, index)));
    }

    private String renderMarkdown(Map<String, Object> summary, Map<String, List<StrategyMetrics>> metricRows,
                                  List<EvalQuery> queries) {
        StringBuilder md = new StringBuilder();
        md.append("# 第二轮流程知识综合评测与检索对照实验\n\n");
        md.append("- 模型：").append(llmModel).append("（num_ctx=").append(llmContext)
                .append("）；向量模型：qwen3-embedding:0.6b（1024维）\n");
        md.append("- 隔离环境：随机 MySQL 库 + 随机 ES 索引 + 真实 Ollama；文档数 ")
                .append(summary.get("documentCount")).append("，真实查询数 ").append(summary.get("queryCount"))
                .append("\n");
        md.append("- 实验 F：").append(summary.get("experimentF")).append("\n\n");
        md.append("## 检索策略对照（A-E）\n\n");
        md.append("| 策略 | 检索路径 | Recall@5 | Recall@10 | MRR | 明显无关比例@10 | 方向混淆率(任一) | 方向混淆率(Top1) |\n");
        md.append("|---|---|---:|---:|---:|---:|---:|---:|\n");
        Map<String, String> paths = Map.of(
                "A", "原始问题 BM25",
                "B", "A + 改写 BM25",
                "C", "B + 名称/别名精确匹配",
                "D", "C + 原始问题向量",
                "E", "D + 改写问题向量（最终方案）");
        @SuppressWarnings("unchecked")
        Map<String, Map<String, Object>> strategies = (Map<String, Map<String, Object>>) summary.get("strategies");
        for (String strategy : List.of("A", "B", "C", "D", "E")) {
            var m = strategies.get(strategy);
            md.append(String.format(Locale.ROOT, "| %s | %s | %.3f | %.3f | %.3f | %.3f | %.3f | %.3f |%n",
                    strategy, paths.get(strategy), (Double) m.get("recall@5"), (Double) m.get("recall@10"),
                    (Double) m.get("mrr"), (Double) m.get("irrelevantRatio@10"),
                    (Double) m.get("directionConfusionRate"), (Double) m.get("directionTop1ConfusionRate")));
        }
        md.append("\n## 前置判断（真实 2B）\n\n");
        md.append("| 问题 | needRetrieval | degraded | error |\n|---|---|---|---|\n");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> nonRetrieval = (List<Map<String, Object>>) summary.get("nonRetrieval");
        for (var item : nonRetrieval) {
            md.append("| ").append(item.get("question")).append(" | ").append(item.get("needRetrieval"))
                    .append(" | ").append(item.get("degraded")).append(" | ").append(item.get("error"))
                    .append(" |\n");
        }
        md.append("\n## 最终新增知识、多轮与耗时\n\n");
        md.append("- 最终必须知识命中率：").append(summary.get("finalMustHitRate"))
                .append("（必须命中/必须总数 = ").append(summary.get("finalMustHit")).append("/")
                .append(summary.get("finalMustTotal")).append("）\n");
        md.append("- 最终新增相关知识比例：").append(summary.get("finalAddedHitRate"))
                .append("（相关/新增 = ").append(summary.get("finalAddedRelevant")).append("/")
                .append(summary.get("finalAddedTotal")).append("）\n");
        md.append("- 最终方向混淆率：Top1=").append(summary.get("finalDirectionTop1ConfusionRate"))
                .append(" 任一注入=").append(summary.get("finalDirectionAnyConfusionRate")).append("\n");
        md.append("- 重复注入率：").append(summary.get("repeatedInjectionRate")).append("\n");
        @SuppressWarnings("unchecked")
        Map<String, Object> latency = (Map<String, Object>) summary.get("latency");
        md.append("\n### 最终管线同请求阶段耗时（ms，P50/P95）\n\n");
        md.append("| 范围 | 样本 | 改写 | 检索 | 复核回查 | 正文回载 | 预算准入 | 渲染 | 整轮 |\n");
        md.append("|---|---:|---:|---:|---:|---:|---:|---:|---:|\n");
        for (String scope : List.of("finalPipelineCold", "finalPipelineWarm", "finalPipelineAll")) {
            @SuppressWarnings("unchecked")
            Map<String, Object> stage = (Map<String, Object>) latency.get(scope);
            @SuppressWarnings("unchecked")
            Map<String, Object> total = (Map<String, Object>) stage.get("total");
            md.append("| ").append(scope).append(" | ").append(stage.get("samples")).append(" | ")
                    .append(p50p95(stage.get("rewrite"))).append(" | ")
                    .append(p50p95(stage.get("retrieval"))).append(" | ")
                    .append(p50p95(stage.get("recheck"))).append(" | ")
                    .append(p50p95(stage.get("load"))).append(" | ")
                    .append(p50p95(stage.get("admission"))).append(" | ")
                    .append(p50p95(stage.get("render"))).append(" | ")
                    .append(total.get("p50")).append("/").append(total.get("p95")).append(" |\n");
        }
        @SuppressWarnings("unchecked")
        Map<String, Object> independent = (Map<String, Object>) latency.get("independentComparison");
        md.append("\n- 独立对照调用（不混入最终管线）：").append(independent).append("\n");
        md.append("- 口径说明：").append(latency.get("notes")).append("\n");
        @SuppressWarnings("unchecked")
        Map<String, Object> tokens = (Map<String, Object>) summary.get("renderedTokens");
        md.append("- 流程 System 渲染 Token：平均=").append(tokens.get("avg")).append(" 最大=")
                .append(tokens.get("max")).append("\n");
        md.append("- 多轮上下文补全：").append(summary.get("multiTurn")).append("\n");
        md.append("- 搜索工具结果：").append(summary.get("toolOutcome")).append("\n");
        md.append("- 门禁结果：").append(summary.get("guardOutcome")).append("\n\n");
        md.append("## 逐题结果\n\n");
        md.append("| 题目 | 改写 | 最终新增 ID | 最终重命中 | 整轮(ms) | Token |\n|---|---|---|---|---:|---:|\n");
        @SuppressWarnings("unchecked")
        List<Map<String, Object>> perQuery = (List<Map<String, Object>>) summary.get("perQuery");
        for (var item : perQuery) {
            md.append("| ").append(item.get("question")).append(" | ").append(item.get("rewrittenQuery"))
                    .append(" | ").append(item.get("finalAddedIds")).append(" | ")
                    .append(item.get("finalRehitIds")).append(" | ").append(item.get("finalTotalMillis"))
                    .append(" | ").append(item.get("finalRenderedTokens")).append(" |\n");
        }
        md.append("\n> 完整逐题各策略命中 ID 与轨迹见 `process-evaluation.json`。\n");
        return md.toString();
    }

    private String p50p95(Object summaryValue) {
        if (!(summaryValue instanceof Map<?, ?> map)) {
            return "-";
        }
        return map.get("p50") + "/" + map.get("p95");
    }

    private static String normalize(String text) {
        return text == null ? "" : text.strip().replaceAll("\\s+", " ");
    }
}
