package com.qiheng.erp.ai.capability.knowledge.metric;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.renderer.MetricKnowledgeRenderer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.capability.sql.SchemaProvider;
import com.qiheng.erp.ai.infrastructure.config.properties.AiMetricProperties;
import com.qiheng.erp.search.config.SearchConfiguration;
import com.qiheng.erp.search.config.SearchProperties;
import com.qiheng.erp.search.rerank.OllamaRerankService;
import com.qiheng.erp.search.rerank.RerankCandidate;
import com.qiheng.erp.search.rerank.RerankRequest;
import com.qiheng.erp.search.rerank.RerankResult;
import com.qiheng.erp.search.rerank.RerankService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/** 真实 MySQL + ES 验证服务编排、回表、权限与降级；评分使用确定性替身，真实模型由 MetricEvaluationV13IT 覆盖。 */
@EnabledIfEnvironmentVariable(named = "ERP_METRIC_IT", matches = "true")
class MetricKnowledgeServiceIT {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private MetricIntegrationSupport support;
    private AiMetricProperties properties;
    private MetricIndexService indexService;
    private MetricKnowledgeService service;
    private RerankService rerankService;

    @BeforeEach
    void setUp() throws Exception {
        String alias = "ai_metric_ks_it_" + System.currentTimeMillis() + "_" + SEQ.incrementAndGet();
        support = new MetricIntegrationSupport(alias,
                System.getenv().getOrDefault("ERP_SEARCH_ES_URL", "http://127.0.0.1:9200"));
        support.deleteTestRows();
        support.insertMetric(9001, "青柠指标甲", "[]", "[\"青柠业务词\"]",
                "青柠测试用途", "青柠数量", "[]", "[\"青柠要求\"]", "件", "warehouse", 1, 1, 0);
        support.insertMetric(9002, "海棠指标乙", "[]", "[\"海棠业务词\"]",
                "海棠测试用途", "海棠数量", "[]", "[\"海棠要求\"]", "件", "sales", 1, 1, 0);
        support.insertMetric(9003, "雪松测试指标", "[]", "[\"雪松业务词\"]",
                "雪松测试用途", "雪松数量", "[]", "[\"雪松要求\"]", "件", "warehouse", 1, 1, 0);
        properties = metricProperties(alias, 0.70, 2,
                System.getenv().getOrDefault("ERP_AI_METRIC_OLLAMA_URL", "http://127.0.0.1:11434"));
        indexService = new MetricIndexService(support.mapper, support.indices, support.documents, properties);
        MetricSyncReport rebuild = indexService.rebuildAll();
        assertThat(rebuild.success()).as(rebuild.error() + " " + rebuild.failures()).isTrue();
        // 本 IT 验证真实 ES/MySQL 上的服务编排、回表、权限与版本复核；确定性评分替身避免
        // 2B 模型波动掩盖业务断言。真实 Ollama 协议、准确率与预算由 MetricEvaluationV13IT 覆盖。
        rerankService = new DeterministicRerankService();
        service = new MetricKnowledgeService(properties, support.search, rerankService, support.mapper,
                new OllamaMetricExtractor(properties, support.objectMapper), schemaProvider(), support.objectMapper);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (service != null) {
            service.close();
        }
        if (support != null) {
            try {
                support.deleteTestRows();
            } finally {
                support.close();
            }
        }
    }

    @Test
    void realQuestionRetrievesMetricKnowledgeAndRecordsTrace() throws Exception {
        MetricTurnResult turn = service.prepareTurn(1L, 100L, List.of("*"),
                "最近哪些商品卖得慢，还占用大量库存资金？", List.of(), null);
        assertThat(turn.metricContext()).isNotEmpty();
        assertThat(turn.trace().routes()).anySatisfy(route -> {
            assertThat(route.source()).isEqualTo("RAW_BM25");
            assertThat(route.failed()).isFalse();
            assertThat(route.hits()).isNotEmpty();
        });
        assertThat(turn.trace().esMillis()).isGreaterThanOrEqualTo(0);
        assertThat(turn.trace().totalMillis()).isGreaterThanOrEqualTo(turn.trace().esMillis());
        assertThat(MetricKnowledgeRuntime.from(turn).rendered().text()).contains(MetricKnowledgeRenderer.MARKER);
        assertThat(turn.metricContext().keySet())
                .containsAnyOf(1005L, 1006L, 1007L, 1009L);
        var rendered = MetricKnowledgeRuntime.from(turn).rendered();
        assertThat(rendered.tokens()).isLessThanOrEqualTo(properties.contextMaxTokens());
        saveTrace("standard-question", turn.trace());
    }

    @Test
    void exactNameAndAliasQueryInjectExpectedMetric() throws Exception {
        MetricTurnResult byName = service.prepareTurn(1L, 101L, List.of("*"), "查询库存金额", List.of(), null);
        assertThat(byName.metricContext()).containsKey(1005L);
        saveTrace("exact-name", byName.trace());

        MetricTurnResult byAlias = service.prepareTurn(1L, 102L, List.of("*"), "库存资金占用是多少", List.of(), null);
        assertThat(byAlias.metricContext()).containsKey(1005L);
        saveTrace("exact-alias", byAlias.trace());
    }

    @Test
    void existingKnowledgeSkipsRerankAndAccumulatesAcrossTurns() {
        MetricTurnResult first = service.prepareTurn(1L, 103L, List.of("*"), "青柠指标甲", List.of(), null);
        assertThat(first.metricContext()).containsKey(9001L);
        assertThat(first.trace().rerankCalled()).isTrue();
        assertThat(first.trace().rerankSucceeded()).isTrue();

        MetricTurnResult second = service.prepareTurn(1L, 103L, List.of("*"), "青柠指标甲", List.of(),
                new LinkedHashMap<>(first.metricContext()));
        assertThat(second.metricContext()).containsKey(9001L);
        // 已有有效指标跳过重排；其他新候选即使被召回也不会重复给已有指标评分
        assertThat(second.trace().scores()).noneMatch(score -> score.id().equals(9001L));
        assertThat(second.trace().selectedIds()).isEmpty();

        MetricTurnResult third = service.prepareTurn(1L, 103L, List.of("*"), "海棠指标乙", List.of(),
                new LinkedHashMap<>(first.metricContext()));
        assertThat(third.metricContext()).containsKeys(9001L, 9002L);
        assertThat(third.trace().selectedIds()).contains(9002L);
    }

    @Test
    void permissionDisabledDeletedAndEmptyScopeAreEnforced() throws Exception {
        MetricTurnResult admin = service.prepareTurn(1L, 104L, List.of("*"), "青柠指标甲 海棠指标乙", List.of(), null);
        Map<Long, MetricDefinition> both = new LinkedHashMap<>(admin.metricContext());
        // 确保两个测试指标都进入会话，便于复核权限与状态
        both.putIfAbsent(9001L, com.qiheng.erp.ai.capability.knowledge.metric.AiMetricConverter.definition(
                support.mapper.selectAnyById(9001L)));
        both.putIfAbsent(9002L, com.qiheng.erp.ai.capability.knowledge.metric.AiMetricConverter.definition(
                support.mapper.selectAnyById(9002L)));

        MetricTurnResult salesOnly = service.prepareTurn(1L, 104L, List.of("sales:query"), "海棠指标乙",
                List.of(), new LinkedHashMap<>(both));
        assertThat(salesOnly.metricContext()).containsKey(9002L).doesNotContainKey(9001L);
        assertThat(salesOnly.trace().warnings()).isNotEmpty();

        MetricTurnResult emptyScope = service.prepareTurn(1L, 104L, List.of(), "青柠指标甲",
                List.of(), new LinkedHashMap<>(Map.of(9002L, both.get(9002L))));
        assertThat(emptyScope.metricContext()).isEmpty();
        assertThat(emptyScope.trace().routes()).isEmpty();
        assertThat(emptyScope.trace().extractionSucceeded()).isFalse();
        assertThat(emptyScope.trace().warnings()).anyMatch(item -> item.contains("无数据模块授权"));

        // 停用后已有知识立即移除
        support.updateMetric(9001, "青柠指标甲", "青柠测试用途", 0, 2, 0);
        MetricTurnResult disabled = service.prepareTurn(1L, 104L, List.of("*"), "青柠业务词",
                List.of(), new LinkedHashMap<>(Map.of(9001L, both.get(9001L))));
        assertThat(disabled.metricContext()).doesNotContainKey(9001L);

        // 逻辑删除后同样移除
        support.updateMetric(9001, "青柠指标甲", "青柠测试用途", 1, 3, 1);
        MetricTurnResult deleted = service.prepareTurn(1L, 104L, List.of("*"), "青柠业务词",
                List.of(), new LinkedHashMap<>(Map.of(9001L, both.get(9001L))));
        assertThat(deleted.metricContext()).doesNotContainKey(9001L);
    }

    @Test
    void indexAndDatabaseVersionMismatchDoesNotReuseOldScore() throws Exception {
        support.updateVersionAndName(9003, "雪松测试指标", 2);
        // 不调用 syncByIds，ES 仍是 version=1，模拟索引滞后
        MetricTurnResult turn = service.prepareTurn(1L, 105L, List.of("*"), "雪松测试指标", List.of(), null);
        assertThat(turn.metricContext()).doesNotContainKey(9003L);
        assertThat(turn.trace().warnings()).anyMatch(item -> item.contains("索引版本与库版本不一致"));
        saveTrace("version-mismatch", turn.trace());
    }

    @Test
    void degradesWhenEsOllamaOrRerankIsUnavailable() throws Exception {
        MetricDefinition existing = com.qiheng.erp.ai.capability.knowledge.metric.AiMetricConverter.definition(
                support.mapper.selectAnyById(9001L));
        // ES 不可用：原文和其他检索路径失败，但已有会话指标保留
        var brokenSearch = brokenSearchService();
        try (var broken = new MetricKnowledgeService(properties, brokenSearch.service(), rerankService,
                support.mapper, new OllamaMetricExtractor(properties, support.objectMapper), schemaProvider(),
                support.objectMapper)) {
            MetricTurnResult esDown = broken.prepareTurn(1L, 106L, List.of("*"), "青柠指标甲",
                    List.of(), new LinkedHashMap<>(Map.of(9001L, existing)));
            assertThat(esDown.metricContext()).containsKey(9001L);
            assertThat(esDown.trace().routes()).allMatch(route -> route.failed() || route.hits().isEmpty());
            assertThat(esDown.trace().warnings()).anyMatch(item -> item.contains("BM25"));
        } finally {
            brokenSearch.close();
        }

        // Ollama 不可用：仅使用原始问题召回
        AiMetricProperties badOllamaProps = metricProperties(support.alias, 0.70, 2, "http://127.0.0.1:1");
        MetricKnowledgeService noExtractor = new MetricKnowledgeService(badOllamaProps, support.search,
                rerankService, support.mapper, new OllamaMetricExtractor(badOllamaProps, support.objectMapper),
                schemaProvider(), support.objectMapper);
        try {
            MetricTurnResult noExtraction = noExtractor.prepareTurn(1L, 106L, List.of("*"), "青柠指标甲",
                    List.of(), new LinkedHashMap<>(Map.of(9001L, existing)));
            assertThat(noExtraction.trace().extractionSucceeded()).isFalse();
            assertThat(noExtraction.trace().warnings()).anyMatch(item -> item.contains("指标提取失败"));
            assertThat(noExtraction.metricContext()).containsKey(9001L);
            assertThat(noExtraction.trace().routes()).anySatisfy(route -> {
                assertThat(route.source()).isEqualTo("RAW_BM25");
                assertThat(route.failed()).isFalse();
            });
        } finally {
            noExtractor.close();
        }

        // Reranker 不可用：新候选不注入，已有指标继续可用
        RerankService badRerank = new OllamaRerankService(
                "http://127.0.0.1:1", "qwen3.5:2b", 300, MetricRerankPrompt.SYSTEM_PROMPT,
                support.objectMapper, false, 8192);
        MetricKnowledgeService noRerank = new MetricKnowledgeService(properties, support.search,
                badRerank, support.mapper, new OllamaMetricExtractor(properties, support.objectMapper),
                schemaProvider(), support.objectMapper);
        try {
            MetricTurnResult rerankDown = noRerank.prepareTurn(1L, 106L, List.of("*"), "雪松测试指标",
                    List.of(), new LinkedHashMap<>(Map.of(9001L, existing)));
            assertThat(rerankDown.metricContext()).containsKey(9001L).doesNotContainKey(9003L);
            assertThat(rerankDown.trace().rerankCalled()).isTrue();
            assertThat(rerankDown.trace().rerankSucceeded()).isFalse();
            assertThat(rerankDown.trace().rerankError()).isNotBlank();
        } finally {
            noRerank.close();
        }
    }

    private SchemaProvider schemaProvider() {
        return permissions -> {
            try {
                return support.schemaSnapshot(permissions);
            } catch (Exception error) {
                throw new IllegalStateException("读取授权 Schema 快照失败", error);
            }
        };
    }

    private BrokenSearch brokenSearchService() {
        SearchProperties bad = new SearchProperties("http://127.0.0.1:1", null, null, 200, 200, 10, 50, 20,
                List.of(support.alias), support.searchProperties.indexFields());
        var configuration = new SearchConfiguration();
        var rest = configuration.searchRest5Client(bad);
        var transport = configuration.searchTransport(rest);
        var client = configuration.elasticsearchClient(transport);
        return new BrokenSearch(configuration.searchService(client, bad), transport, rest);
    }

    private AiMetricProperties metricProperties(String alias, double threshold, int attempts, String ollamaUrl) {
        return new AiMetricProperties(true, alias, 10, 5f, 4f, 3f, 1f, attempts, 20, 12000,
                30, 3, true, 256, 5000, new AiMetricProperties.Extractor(ollamaUrl, "qwen3.5:2b", 15000, 4, 32, 8192),
                new AiMetricProperties.Fusion(5, 0.5, 0.3, 0.2, 0.0, threshold, 4), false);
    }

    private void saveTrace(String name, MetricRetrievalTrace trace) throws Exception {
        String base = System.getenv("ERP_METRIC_EVIDENCE_DIR");
        if (base == null || base.isBlank()) {
            return;
        }
        Path dir = Path.of(base);
        Files.createDirectories(dir);
        Files.writeString(dir.resolve("metric-service-" + name + ".json"),
                new ObjectMapper().writerWithDefaultPrettyPrinter().writeValueAsString(trace));
    }

    /** 测试专用确定性评分器：只按测试问题选择目标 ID，不模拟真实模型质量。 */
    private static final class DeterministicRerankService implements RerankService {
        @Override
        public RerankResult rerank(RerankRequest request, java.time.Duration timeout) {
            String query = request.query();
            java.util.Set<String> high = new java.util.HashSet<>();
            if (query.contains("青柠指标甲")) {
                high.add("9001");
            }
            if (query.contains("海棠指标乙")) {
                high.add("9002");
            }
            if (query.contains("雪松测试指标")) {
                high.add("9003");
            }
            if (query.contains("库存资金占用") || query.contains("库存金额")) {
                high.add("1005");
            }
            if (query.contains("卖得慢")) {
                high.addAll(java.util.Set.of("1005", "1006", "1007"));
            }
            List<RerankResult.RerankScore> scores = new java.util.ArrayList<>();
            for (int index = 0; index < request.candidates().size(); index++) {
                RerankCandidate candidate = request.candidates().get(index);
                scores.add(new RerankResult.RerankScore(candidate.id(), index,
                        high.contains(candidate.id()) ? 0.9 : 0.1));
            }
            return new RerankResult("deterministic-test", scores, 1);
        }
    }

    private record BrokenSearch(com.qiheng.erp.search.SearchService service,
                                co.elastic.clients.transport.rest5_client.Rest5ClientTransport transport,
                                co.elastic.clients.transport.rest5_client.low_level.Rest5Client rest) {
        void close() {
            try {
                transport.close();
            } catch (Exception ignored) {
            }
            try {
                rest.close();
            } catch (Exception ignored) {
            }
        }
    }
}
