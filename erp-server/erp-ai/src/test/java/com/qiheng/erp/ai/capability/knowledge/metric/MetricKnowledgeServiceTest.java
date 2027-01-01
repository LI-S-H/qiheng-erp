package com.qiheng.erp.ai.capability.knowledge.metric;


import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDependency;
import com.qiheng.erp.ai.capability.sql.SchemaProvider;
import com.qiheng.erp.ai.infrastructure.config.properties.AiMetricProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiMetric;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiMetricMapper;
import com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot;
import com.qiheng.erp.search.ExactSearchRequest;
import com.qiheng.erp.search.KeywordSearchRequest;
import com.qiheng.erp.search.SearchScope;
import com.qiheng.erp.search.SearchService;
import com.qiheng.erp.search.SearchUnavailableException;
import com.qiheng.erp.search.model.MultiSearchResult;
import com.qiheng.erp.search.model.SearchHit;
import com.qiheng.erp.search.model.SearchRequestSpec;
import com.qiheng.erp.search.model.SearchResult;
import com.qiheng.erp.search.rerank.RerankCandidate;
import com.qiheng.erp.search.rerank.RerankException;
import com.qiheng.erp.search.rerank.RerankRequest;
import com.qiheng.erp.search.rerank.RerankResult;
import com.qiheng.erp.search.rerank.RerankService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 不依赖真实 ES、MySQL、Ollama、Reranker 的指标知识服务降级、合并、回表与复核单测。 */
class MetricKnowledgeServiceTest {

    private AiMetricMapper mapper;
    private SearchService searchService;
    private RerankService rerankService;
    private OllamaMetricExtractor extractor;
    private SchemaProvider schemaProvider;
    private final ObjectMapper objectMapper = new ObjectMapper();
    private Map<Long, AiMetric> rows;
    private AuthorizedSchemaSnapshot snapshot;

    @BeforeEach
    void setUp() {
        mapper = mock(AiMetricMapper.class);
        searchService = mock(SearchService.class);
        rerankService = mock(RerankService.class);
        extractor = mock(OllamaMetricExtractor.class);
        schemaProvider = mock(SchemaProvider.class);
        rows = new HashMap<>();
        snapshot = AuthorizedSchemaSnapshot.of("schema", List.of(
                        new AuthorizedSchemaSnapshot.Table("stock_bill", "库存流水", "warehouse", false, "id"),
                        new AuthorizedSchemaSnapshot.Table("warehouse_stock", "库存", "warehouse", false, "id")),
                Map.of(
                        "stock_bill", List.of(
                                new AuthorizedSchemaSnapshot.Column("id", false, true),
                                new AuthorizedSchemaSnapshot.Column("change_qty", false, false),
                                new AuthorizedSchemaSnapshot.Column("confirmed_at", false, false)),
                        "warehouse_stock", List.of(
                                new AuthorizedSchemaSnapshot.Column("id", false, true),
                                new AuthorizedSchemaSnapshot.Column("stock_qty", false, false))));
        when(schemaProvider.provideFreshSnapshot(anyList())).thenReturn(snapshot);
        when(mapper.selectAnyByIds(anyCollection())).thenAnswer(invocation -> {
            Collection<Long> ids = invocation.getArgument(0);
            List<AiMetric> result = new ArrayList<>();
            for (Long id : ids) {
                AiMetric row = rows.get(id);
                if (row != null) {
                    result.add(row);
                }
            }
            return result;
        });
        when(mapper.selectEnabledNameHintsByModules(anyCollection())).thenReturn(List.of());
        when(mapper.selectEnabledNameHintsAll()).thenReturn(List.of());
        when(extractor.extract(anyString(), anyString(), anyList(), any(Duration.class))).thenReturn(MetricExtraction.EMPTY);
    }

    @Test
    void searchToolByIdRespectsPermissionsAndVisibleVersions() {
        rows.put(1005L, row(1005L, "库存金额", "warehouse", 1, 2, 0, List.of()));
        when(mapper.selectAnyById(1005L)).thenReturn(rows.get(1005L));
        try (var service = service(defaultProperties())) {
            var first = service.searchForTool(List.of("warehouse:query"), "1005", Map.of());
            assertThat(first.definitions()).extracting(MetricDefinition::id).containsExactly(1005L);
            assertThat(first.alreadyPresent()).isFalse();
            var present = service.searchForTool(List.of("warehouse:query"), "ID:1005", Map.of(1005L, 2));
            assertThat(present.definitions()).isEmpty();
            assertThat(present.alreadyPresent()).isTrue();
            var updated = service.searchForTool(List.of("warehouse:query"), "1005", Map.of(1005L, 1));
            assertThat(updated.definitions()).extracting(MetricDefinition::id).containsExactly(1005L);
            var denied = service.searchForTool(List.of("sales:query"), "1005", Map.of());
            assertThat(denied.definitions()).isEmpty();
            assertThat(denied.alreadyPresent()).isFalse();
        }
    }

    @Test
    void emptyAuthorizationSkipsSearchExtractionRerankAndClearsExisting() {
        MetricDefinition existing = definition(100, "库存周转率", 1);
        try (var service = service(defaultProperties())) {
            MetricTurnResult result = service.prepareTurn(1L, 10L, List.of("ai:assistant:use"),
                    "库存周转率怎么算", List.of(), Map.of(100L, existing));

            assertThat(result.metricContext()).isEmpty();
            assertThat(result.trace().routes()).isEmpty();
            assertThat(result.trace().extractionSucceeded()).isFalse();
            assertThat(result.trace().rerankCalled()).isFalse();
            assertThat(result.trace().warnings())
                    .anyMatch(text -> text.contains("无数据模块授权"))
                    .anyMatch(text -> text.contains("已移除会话中已有指标"));
            verifyNoInteractions(searchService, rerankService, extractor, mapper);
        }
    }

    private static AiMetricProperties withWindow(int limit) {
        return new AiMetricProperties(true, "ai_metric", 10, 5f, 4f, 3f, 1f, 2, 20, 12000,
                30, 3, true, 256, 5000, defaultProperties().extractor(),
                new AiMetricProperties.Fusion(5, 0.5, 0.3, 0.2, 0.0, 0.70, limit), false);
    }

    @Test
    void admissionReceivesScoreOrderInsteadOfSearchOrIdOrder() {
        rows.put(1L, row(1, "库存金额", "warehouse", 1, 1, 0, List.of()));
        rows.put(2L, row(2, "可用库存", "warehouse", 1, 1, 0, List.of()));
        rows.put(3L, row(3, "账面库存", "warehouse", 1, 1, 0, List.of()));
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result(
                hit(1, "库存金额", 1, 1), hit(2, "可用库存", 1, 2), hit(3, "账面库存", 1, 3)));
        when(rerankService.rerank(any(RerankRequest.class), any(Duration.class))).thenReturn(rerank(
                Map.of(1L, 0.85, 2L, 0.98, 3L, 0.90)));
        try (var service = service(withWindow(3))) {
            var result = service.prepareTurn(1L, 11L, List.of("warehouse:query"), "库存", List.of(), null);
            assertThat(result.addedIds()).containsExactly(2L, 3L, 1L);
        }
    }

    @Test
    void visibleWinnerOccupiesOnlySlotForPreparationAndTool() {
        rows.put(1L, row(1, "库存金额", "warehouse", 1, 1, 0, List.of()));
        rows.put(2L, row(2, "可用库存", "warehouse", 1, 1, 0, List.of()));
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result(hit(2, "可用库存", 1, 1), hit(1, "库存金额", 1, 2)));
        when(rerankService.rerank(any(RerankRequest.class), any(Duration.class))).thenReturn(rerank(Map.of(1L, 0.99, 2L, 0.95)));
        try (var service = service(withWindow(1))) {
            var permissions = List.of("warehouse:query");
            var result = service.prepareTurn(1L, 11L, permissions, "库存", List.of(),
                    Map.of(1L, definition(1, "库存金额", 1)));
            assertThat(result.metricContext()).containsOnlyKeys(1L);
            assertThat(result.trace().selectedIds()).isEmpty();
            var tool = service.searchForTool(permissions, "库存", Map.of(1L, 1));
            assertThat(tool.alreadyPresent()).isTrue();
            assertThat(tool.trace().selectedIds()).isEmpty();
            assertThat(tool.trace().rerankSucceeded()).isTrue();
        }
    }

    @Test
    void explicitToolStillUsesRawHitsWhenAutomaticRetrievalWouldSkip() {
        rows.put(1L, row(1, "库存金额", "warehouse", 1, 1, 0, List.of()));
        when(extractor.extract(anyString(), anyString(), anyList(), any(Duration.class)))
                .thenReturn(new MetricExtraction(List.of(), List.of(), false));
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result(hit(1, "库存金额", 1, 1)));
        when(rerankService.rerank(any(RerankRequest.class), any(Duration.class)))
                .thenReturn(rerank(Map.of(1L, 1.0)));
        try (var service = service(defaultProperties())) {
            var result = service.searchForTool(List.of("warehouse:query"), "库存金额", Map.of());
            assertThat(result.definitions()).extracting(MetricDefinition::id).containsExactly(1L);
        }
    }

    @Test
    void skipDiscardsRawHitsButKeepsRevalidatedContext() {
        rows.put(100L, row(100, "库存周转率", "warehouse", 1, 1, 0, List.of()));
        when(extractor.extract(anyString(), anyString(), anyList(), any(Duration.class)))
                .thenReturn(new MetricExtraction(List.of(), List.of(), false));
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result(hit(200, "库存金额", 1, 1)));
        try (var service = service(defaultProperties())) {
            MetricTurnResult result = service.prepareTurn(1L, 11L, List.of("warehouse:query"),
                    "调整入库草稿需要填写原因吗", List.of(), Map.of(100L, definition(100, "库存周转率", 1)));
            assertThat(result.metricContext()).containsOnlyKeys(100L);
            assertThat(result.trace().extraction().needRetrieval()).isFalse();
            assertThat(result.trace().selectedIds()).isEmpty();
            assertThat(result.trace().rerankCalled()).isFalse();
            verify(searchService).keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                    eq(MetricCandidate.class));
            verify(searchService, never()).multiSearch(anyList(), any(SearchScope.class), eq(MetricCandidate.class));
            verifyNoInteractions(rerankService);
        }
    }

    @Test
    void injectsOnlyValidatedCandidatesSkipsExistingAndAppliesThreshold() {
        rows.put(100L, row(100, "库存周转率", "warehouse", 1, 1, 0, List.of()));
        rows.put(200L, row(200, "库存金额", "warehouse", 1, 1, 0, List.of(
                new MetricDependency("库存与价格", List.of("stock_bill", "warehouse_stock"),
                        "按 confirmed_at 汇总 change_qty"))));
        rows.put(400L, row(400, "停用边界指标", "warehouse", 1, 2, 0, List.of()));
        when(mapper.selectEnabledNameHintsByModules(anyCollection())).thenReturn(List.of(
                new AiMetric().setId(200L).setName("库存金额")));
        when(extractor.extract(anyString(), anyString(), anyList(), any(Duration.class)))
                .thenReturn(new MetricExtraction(List.of("库存周转率"), List.of("滞销"), true));
        SearchResult<MetricCandidate> raw = result(
                hit(100, "库存周转率", 1, 1), hit(200, "库存金额", 1, 2),
                hit(300, "低于阈值指标", 1, 3), hit(400, "停用边界指标", 1, 4));
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(raw);
        MultiSearchResult<MetricCandidate> multi = new MultiSearchResult<>(7L, List.of(
                new MultiSearchResult.Route<>(0, result(hit(200, "库存金额", 1, 1)), null),
                new MultiSearchResult.Route<>(1, result(hit(200, "库存金额", 1, 1)), null)));
        when(searchService.multiSearch(anyList(), any(SearchScope.class), eq(MetricCandidate.class)))
                .thenReturn(multi);
        when(rerankService.rerank(any(RerankRequest.class), any(Duration.class))).thenReturn(rerank(
                Map.of(100L, 0.95, 200L, 0.85, 300L, 0.69, 400L, 0.70)));
        Map<Long, MetricDefinition> existing = Map.of(100L, definition(100, "库存周转率", 1));

        try (var service = service(defaultProperties())) {
            MetricTurnResult result = service.prepareTurn(1L, 11L, List.of("warehouse:query"),
                    "其中哪些商品库存积压", List.of(new com.qiheng.erp.ai.capability.knowledge.common.model.ConversationTurn(
                            "上次问题", "上次回答")),
                    existing);

            assertThat(result.metricContext()).containsOnlyKeys(100L, 200L);
            assertThat(result.metricContext().get(200L).name()).isEqualTo("库存金额");
            assertThat(result.metricContext().get(200L).dependencies()).hasSize(1);
            assertThat(result.trace().selectedIds()).containsExactly(200L);
            assertThat(result.trace().rerankCalled()).isTrue();
            assertThat(result.trace().rerankSucceeded()).isTrue();
            assertThat(result.trace().threshold()).isEqualTo(0.70);
            assertThat(result.trace().scores()).extracting(MetricRetrievalTrace.ScoredTrace::id)
                    .containsExactly(100L, 200L, 300L, 400L);
            assertThat(result.trace().scores()).extracting(MetricRetrievalTrace.ScoredTrace::passed)
                    .containsExactly(true, true, false, true);
            assertThat(result.trace().warnings())
                    .anyMatch(text -> text.contains("索引版本与库版本不一致"));

            ArgumentCaptor<RerankRequest> rerankCaptor = ArgumentCaptor.forClass(RerankRequest.class);
            verify(rerankService).rerank(rerankCaptor.capture(), any(Duration.class));
            RerankRequest rerankRequest = rerankCaptor.getValue();
            assertThat(rerankRequest.candidates()).extracting(RerankCandidate::id)
                    .containsExactly("100", "200", "300", "400");
            assertThat(rerankRequest.candidates().stream().map(RerankCandidate::content).toList())
                    .anyMatch(content -> content.contains("库存金额") && content.contains("名称：")
                            && content.contains("定义：") && !content.contains("业务词"));
            assertThat(rerankRequest.query()).contains("其中哪些商品库存积压", "追问上下文", "用户：上次问题")
                    .doesNotContain("助手：上次回答");

            ArgumentCaptor<List<? extends SearchRequestSpec>> batch = ArgumentCaptor.forClass(List.class);
            ArgumentCaptor<SearchScope> scopes = ArgumentCaptor.forClass(SearchScope.class);
            verify(searchService).multiSearch(batch.capture(), scopes.capture(), eq(MetricCandidate.class));
            assertThat(batch.getValue()).hasSize(2);
            assertThat(batch.getValue().get(0)).isInstanceOf(ExactSearchRequest.class);
            ExactSearchRequest exact = (ExactSearchRequest) batch.getValue().get(0);
            assertThat(exact.values()).containsExactly("库存周转率");
            assertThat(exact.fields()).containsExactly("name.keyword", "aliases.keyword");
            assertThat(batch.getValue().get(1)).isInstanceOf(KeywordSearchRequest.class);
            KeywordSearchRequest expanded = (KeywordSearchRequest) batch.getValue().get(1);
            assertThat(expanded.query()).isEqualTo("滞销");
            assertThat(scopes.getValue().permissionFilter()).isPresent();
            assertThat(scopes.getValue().permissionFilter().get().isTerms()).isTrue();
            assertThat(scopes.getValue().permissionFilter().get().terms().field()).isEqualTo("moduleCode");
            verify(mapper).selectEnabledNameHintsByModules(org.mockito.ArgumentMatchers.argThat(
                    modules -> modules.contains("warehouse") && modules.size() == 1));
        }
    }

    @Test
    void rerankRetriesTransientFailureAndInjectsAfterValidResponse() {
        rows.put(200L, row(200, "库存金额", "warehouse", 1, 1, 0, List.of()));
        when(extractor.extract(anyString(), anyString(), anyList(), any(Duration.class))).thenReturn(MetricExtraction.EMPTY);
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result(hit(200, "库存金额", 1, 1)));
        when(rerankService.rerank(any(RerankRequest.class), any(Duration.class)))
                .thenReturn(new RerankResult("rerank-test", List.of(), 1))
                .thenReturn(rerank(Map.of(200L, 0.9)));
        AiMetricProperties properties = properties(0.70, 2, 20, 3);

        try (var service = service(properties)) {
            MetricTurnResult result = service.prepareTurn(1L, 12L, List.of("warehouse:query"),
                    "库存金额", List.of(), null);

            assertThat(result.metricContext()).containsOnlyKeys(200L);
            assertThat(result.trace().rerankCalled()).isTrue();
            assertThat(result.trace().rerankSucceeded()).isTrue();
            assertThat(result.trace().selectedIds()).containsExactly(200L);
            verify(rerankService, times(2)).rerank(any(RerankRequest.class), any(Duration.class));
            verify(searchService, never()).multiSearch(anyList(), any(SearchScope.class),
                    eq(MetricCandidate.class));
        }
    }

    @Test
    void rerankFailureInSecondBatchRejectsAllNewCandidates() {
        rows.put(200L, row(200, "库存金额", "warehouse", 1, 1, 0, List.of()));
        rows.put(201L, row(201, "库存周转率", "warehouse", 1, 1, 0, List.of()));
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result(
                hit(200, "库存金额", 1, 1), hit(201, "库存周转率", 1, 2)));
        when(rerankService.rerank(any(RerankRequest.class), any(Duration.class)))
                .thenReturn(new RerankResult("rerank-test", List.of(
                        new RerankResult.RerankScore("200", 0, 0.9)), 1))
                .thenThrow(new RerankException("bad response"));
        AiMetricProperties properties = properties(0.70, 1, 1, 3);

        try (var service = service(properties)) {
            MetricTurnResult result = service.prepareTurn(1L, 13L, List.of("warehouse:query"),
                    "库存", List.of(), null);

            assertThat(result.metricContext()).isEmpty();
            assertThat(result.trace().rerankCalled()).isTrue();
            assertThat(result.trace().rerankSucceeded()).isFalse();
            assertThat(result.trace().rerankError()).contains("RerankException", "bad response");
            assertThat(result.trace().scores()).isEmpty();
            assertThat(result.trace().selectedIds()).isEmpty();
            assertThat(result.trace().warnings()).anyMatch(text -> text.contains("指标重排失败"));
            verify(rerankService, times(2)).rerank(any(RerankRequest.class), any(Duration.class));
            verify(mapper, never()).selectAnyByIds(anyCollection());
        }
    }

    @Test
    void rawSearchFailureStillInjectsFromExpandedPartialMultiSearch() {
        rows.put(200L, row(200, "库存金额", "warehouse", 1, 1, 0, List.of()));
        when(extractor.extract(anyString(), anyString(), anyList(), any(Duration.class)))
                .thenReturn(new MetricExtraction(List.of("库存周转率"), List.of("滞销"), true));
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenThrow(new SearchUnavailableException("es down"));
        when(searchService.multiSearch(anyList(), any(SearchScope.class), eq(MetricCandidate.class)))
                .thenReturn(new MultiSearchResult<>(9L, List.of(
                        new MultiSearchResult.Route<>(0, null, "子查询失败：503"),
                        new MultiSearchResult.Route<>(1, result(hit(200, "库存金额", 1, 1)), null))));
        when(rerankService.rerank(any(RerankRequest.class), any(Duration.class))).thenReturn(rerank(Map.of(200L, 0.8)));

        var props = new AiMetricProperties(true, "ai_metric", 10, 5f, 4f, 3f, 1f, 2, 10, 12000,
                30, 3, true, 256, 5000, null, null, false);
        try (var service = service(props)) {
            MetricTurnResult result = service.prepareTurn(1L, 14L, List.of("warehouse:query"),
                    "库存积压", List.of(), null);

            assertThat(result.metricContext()).containsOnlyKeys(200L);
            var tool = service.searchForTool(List.of("warehouse:query"), "库存积压", Map.of());
            assertThat(tool.definitions()).hasSize(1);
            assertThat(tool.trace().scores()).isEqualTo(result.trace().scores());
            assertThat(result.trace().scores().getFirst().finalScore())
                    .isCloseTo(0.86, org.assertj.core.data.Offset.offset(1e-9));
            assertThat(result.trace().extractionSucceeded()).isTrue();
            assertThat(result.trace().routes()).hasSize(3);
            assertThat(result.trace().routes().get(0).source()).isEqualTo("RAW_BM25");
            assertThat(result.trace().routes().get(0).failed()).isTrue();
            assertThat(result.trace().routes().get(1).source()).isEqualTo("EXACT_NAME");
            assertThat(result.trace().routes().get(1).failed()).isTrue();
            assertThat(result.trace().routes().get(2).source()).isEqualTo("EXPANDED_KEYWORDS");
            assertThat(result.trace().routes().get(2).failed()).isFalse();
            assertThat(result.trace().warnings())
                    .anyMatch(text -> text.contains("原文 BM25 查询失败"))
                    .anyMatch(text -> text.contains("EXACT_NAME 查询失败"));
        }
    }

    @Test
    void extractionFailureFallsBackToRawRetrievalOnly() {
        rows.put(200L, row(200, "库存金额", "warehouse", 1, 1, 0, List.of()));
        when(extractor.extract(anyString(), anyString(), anyList(), any(Duration.class)))
                .thenThrow(new MetricExtractionException("ollama down"));
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result(hit(200, "库存金额", 1, 1)));
        when(rerankService.rerank(any(RerankRequest.class), any(Duration.class))).thenReturn(rerank(Map.of(200L, 0.9)));

        try (var service = service(defaultProperties())) {
            MetricTurnResult result = service.prepareTurn(1L, 15L, List.of("warehouse:query"),
                    "库存金额", List.of(), null);

            assertThat(result.metricContext()).containsOnlyKeys(200L);
            assertThat(result.trace().extractionSucceeded()).isFalse();
            assertThat(result.trace().routes()).hasSize(1);
            assertThat(result.trace().routes().getFirst().source()).isEqualTo("RAW_BM25");
            assertThat(result.trace().warnings()).anyMatch(text -> text.contains("指标提取失败"));
            verify(searchService, never()).multiSearch(anyList(), any(SearchScope.class),
                    eq(MetricCandidate.class));
        }
    }

    @Test
    void loadBackRejectsDisabledDeletedUnauthorizedMissingAndVersionMismatch() {
        rows.put(1L, row(1, "停用指标", "warehouse", 0, 1, 0, List.of()));
        rows.put(2L, row(2, "删除指标", "warehouse", 1, 1, 1, List.of()));
        rows.put(3L, row(3, "越权指标", "sales", 1, 1, 0, List.of()));
        rows.put(5L, row(5, "版本变化指标", "warehouse", 1, 2, 0, List.of()));
        when(extractor.extract(anyString(), anyString(), anyList(), any(Duration.class))).thenReturn(MetricExtraction.EMPTY);
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result(
                hit(1, "停用指标", 1, 1), hit(2, "删除指标", 1, 2), hit(3, "越权指标", 1, 3),
                hit(4, "不存在指标", 1, 4), hit(5, "版本变化指标", 1, 5)));
        when(rerankService.rerank(any(RerankRequest.class), any(Duration.class))).thenReturn(rerank(
                Map.of(1L, 0.9, 2L, 0.9, 3L, 0.9, 4L, 0.9, 5L, 0.9)));

        try (var service = service(withWindow(5))) {
            MetricTurnResult result = service.prepareTurn(1L, 16L, List.of("warehouse:query"),
                    "库存", List.of(), null);

            assertThat(result.metricContext()).isEmpty();
            assertThat(result.trace().rerankSucceeded()).isTrue();
            assertThat(result.trace().selectedIds()).isEmpty();
            assertThat(result.trace().warnings())
                    .anyMatch(text -> text.contains("停用或删除"))
                    .anyMatch(text -> text.contains("无模块权限"))
                    .anyMatch(text -> text.contains("索引版本与库版本不一致"))
                    .anyMatch(text -> text.contains("均未通过回表复核"));
            // 评分通过但回表全部被拒绝时，需要与正常低分或无命中区分。
            assertThat(MetricKnowledgeRuntime.from(result).notices()).contains("本轮部分指标未能完成核实，请说明限制或稍后重试。");
            @SuppressWarnings("unchecked")
            ArgumentCaptor<Collection<Long>> ids = ArgumentCaptor.forClass(Collection.class);
            verify(mapper).selectAnyByIds(ids.capture());
            assertThat(ids.getValue()).containsExactly(1L, 2L, 3L, 4L, 5L);
        }
    }

    @Test
    void loadBackMapperFailureDoesNotInjectNewCandidates() {
        when(extractor.extract(anyString(), anyString(), anyList(), any(Duration.class))).thenReturn(MetricExtraction.EMPTY);
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result(hit(200, "库存金额", 1, 1)));
        when(rerankService.rerank(any(RerankRequest.class), any(Duration.class))).thenReturn(rerank(Map.of(200L, 0.9)));
        when(mapper.selectAnyByIds(anyCollection())).thenThrow(new IllegalStateException("db down"));

        try (var service = service(defaultProperties())) {
            MetricTurnResult result = service.prepareTurn(1L, 17L, List.of("warehouse:query"),
                    "库存金额", List.of(), null);

            assertThat(result.metricContext()).isEmpty();
            assertThat(result.trace().selectedIds()).isEmpty();
            assertThat(result.trace().warnings()).anyMatch(text -> text.contains("回表读取失败"));
        }
    }

    @Test
    void revalidateOnlyRefreshesVersionAndRemovesRevokedDisabledDeletedMetrics() {
        rows.put(1L, row(1, "库存周转率", "warehouse", 1, 3, 0, List.of()));
        rows.put(2L, row(2, "越权指标", "sales", 1, 1, 0, List.of()));
        rows.put(3L, row(3, "停用指标", "warehouse", 0, 1, 0, List.of()));
        rows.put(4L, row(4, "删除指标", "warehouse", 1, 1, 1, List.of()));
        Map<Long, MetricDefinition> existing = new LinkedHashMap<>();
        existing.put(1L, definition(1, "库存周转率", 1));
        existing.put(2L, definition(2, "越权指标", 1));
        existing.put(3L, definition(3, "停用指标", 1));
        existing.put(4L, definition(4, "删除指标", 1));
        existing.put(5L, definition(5, "不存在指标", 1));

        try (var service = service(defaultProperties())) {
            MetricTurnResult result = service.revalidateOnly(List.of("warehouse:query"), existing);

            assertThat(result.metricContext()).containsOnlyKeys(1L);
            assertThat(result.metricContext().get(1L).version()).isEqualTo(3);
            assertThat(result.trace().routes()).isEmpty();
            assertThat(result.trace().rerankCalled()).isFalse();
            assertThat(result.trace().warnings())
                    .anyMatch(text -> text.contains("最新版本刷新"))
                    .anyMatch(text -> text.contains("权限变化"))
                    .anyMatch(text -> text.contains("停用或删除"));
            assertThat(MetricKnowledgeRuntime.from(result).notices())
                    .anyMatch(text -> text.contains("v1") && text.contains("v3") && text.contains("口径变化"));
            verify(mapper).selectAnyByIds(anyCollection());
            verifyNoInteractions(searchService, rerankService, extractor);
        }
    }

    @Test
    void revalidateOnlyFailsClosedWhenMapperThrows() {
        rows.put(1L, row(1, "库存周转率", "warehouse", 1, 1, 0, List.of()));
        when(mapper.selectAnyByIds(anyCollection())).thenThrow(new IllegalStateException("db down"));

        try (var service = service(defaultProperties())) {
            MetricTurnResult result = service.revalidateOnly(List.of("warehouse:query"),
                    Map.of(1L, definition(1, "库存周转率", 1)));

            assertThat(result.metricContext()).isEmpty();
            assertThat(result.trace().warnings()).anyMatch(text -> text.contains("复核失败"));
            verifyNoInteractions(searchService, rerankService, extractor);
        }
    }

    @Test
    void adminScopeUsesUnrestrictedSearchAndAllEnabledNameHints() {
        rows.put(200L, row(200, "库存金额", "warehouse", 1, 1, 0, List.of()));
        when(mapper.selectEnabledNameHintsAll()).thenReturn(List.of(
                new AiMetric().setId(200L).setName("库存金额")));
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result(hit(200, "库存金额", 1, 1)));
        when(rerankService.rerank(any(RerankRequest.class), any(Duration.class))).thenReturn(rerank(Map.of(200L, 0.9)));

        try (var service = service(defaultProperties())) {
            MetricTurnResult result = service.prepareTurn(1L, 18L, List.of("*"), "库存金额", List.of(), null);

            assertThat(result.metricContext()).containsOnlyKeys(200L);
            ArgumentCaptor<SearchScope> scope = ArgumentCaptor.forClass(SearchScope.class);
            verify(searchService).keywordSearch(any(KeywordSearchRequest.class), scope.capture(),
                    eq(MetricCandidate.class));
            assertThat(scope.getValue().isUnrestricted()).isTrue();
            assertThat(scope.getValue().permissionFilter()).isEmpty();
            verify(mapper).selectEnabledNameHintsAll();
            verify(mapper, never()).selectEnabledNameHintsByModules(anyCollection());
        }
    }

    @Test
    void rawSearchAndModelExtractionRunInParallel() {
        CountDownLatch bothStarted = new CountDownLatch(2);
        AtomicBoolean parallel = new AtomicBoolean(true);
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenAnswer(invocation -> {
                    bothStarted.countDown();
                    if (!bothStarted.await(3, TimeUnit.SECONDS)) {
                        parallel.set(false);
                    }
                    return result();
                });
        when(extractor.extract(anyString(), anyString(), anyList(), any(Duration.class))).thenAnswer(invocation -> {
            bothStarted.countDown();
            if (!bothStarted.await(3, TimeUnit.SECONDS)) {
                parallel.set(false);
            }
            return MetricExtraction.EMPTY;
        });

        try (var service = service(defaultProperties())) {
            MetricTurnResult result = service.prepareTurn(1L, 20L, List.of("warehouse:query"),
                    "库存", List.of(), null);

            assertThat(parallel).isTrue();
            assertThat(result.trace().extractionSucceeded()).isTrue();
            assertThat(result.trace().routes()).singleElement().satisfies(route -> {
                assertThat(route.source()).isEqualTo("RAW_BM25");
                assertThat(route.failed()).isFalse();
            });
        }
    }

    @Test
    void runtimeFiltersDependenciesByAuthorizedSchemaTablesAndColumns() {
        rows.put(1L, row(1, "跨表指标", "warehouse", 1, 1, 0, List.of(
                new MetricDependency("授权依赖", List.of("stock_bill"), "按 confirmed_at 汇总 change_qty"),
                new MetricDependency("越权表依赖", List.of("sales_order"), "读取 sales_order"),
                new MetricDependency("越权列依赖", List.of("stock_bill"), "读取 secret_column"))));
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result());

        try (var service = service(defaultProperties())) {
            MetricTurnResult result = service.prepareTurn(1L, 19L, List.of("warehouse:query"),
                    "跨表指标", List.of(), Map.of(1L, definition(1, "跨表指标", 1)));

            assertThat(MetricKnowledgeRuntime.from(result).authorizedTables()).containsExactlyInAnyOrder(
                    "stock_bill", "warehouse_stock");
            String analysis = MetricKnowledgeRuntime.from(result).forAgent(MetricKnowledgeRuntime.AGENT_ANALYSIS)
                    .rendered().text();
            assertThat(analysis).contains("授权依赖", "confirmed_at", "change_qty", "不能据此计算");
            assertThat(analysis).doesNotContain("sales_order", "secret_column", "读取 sales_order",
                    "读取 secret_column");
        }
    }

    @Test
    void revalidateOnlyWarnsSameNameDifferentFormulaConflict() {
        rows.put(1L, row(1, "同名指标", "warehouse", 1, 1, 0, List.of()));
        rows.put(2L, row(2, "同名指标", "warehouse", 1, 1, 0, List.of()));
        Map<Long, MetricDefinition> existing = new LinkedHashMap<>();
        existing.put(1L, definition(1, "同名指标", 1));
        existing.put(2L, definition(2, "同名指标", 1));

        try (var service = service(defaultProperties())) {
            MetricTurnResult result = service.revalidateOnly(List.of("warehouse:query"), existing);

            assertThat(result.metricContext()).containsOnlyKeys(1L, 2L);
            assertThat(result.trace().warnings())
                    .anyMatch(text -> text.contains("需要向用户澄清") && text.contains("同名指标"));
            assertThat(MetricKnowledgeRuntime.from(result).rendered().text())
                    .contains("多个不同口径定义", "ID：1、2", "必须先向用户澄清");
        }
    }

    @Test
    void missingExplicitTargetNoticeIsPerTurnAndHistorySatisfiesNextTurn() {
        rows.put(1005L, row(1005, "库存金额", "warehouse", 1, 1, 0, List.of()));
        when(extractor.extract(anyString(), anyString(), anyList(), any(Duration.class)))
                .thenReturn(new MetricExtraction(List.of("库存周转率"), List.of(), true))
                .thenReturn(new MetricExtraction(List.of("库存金额"), List.of(), true));
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result());
        when(searchService.multiSearch(anyList(), any(SearchScope.class), eq(MetricCandidate.class)))
                .thenReturn(new MultiSearchResult<>(1L, List.of(
                        new MultiSearchResult.Route<>(0, result(), null),
                        new MultiSearchResult.Route<>(1, result(), null))));
        Map<Long, MetricDefinition> existing = Map.of(1005L, definition(1005, "库存金额", 1));

        try (var service = service(defaultProperties())) {
            MetricTurnResult missing = service.prepareTurn(1L, 21L, List.of("warehouse:query"),
                    "再加上库存周转率", List.of(), existing);
            assertThat(missing.metricContext()).containsOnlyKeys(1005L);
            assertThat(MetricKnowledgeRuntime.from(missing).notices()).contains("本轮未新增指标知识。");
            assertThat(MetricKnowledgeRuntime.from(missing).notices()).noneMatch(text -> text.contains("库存周转率"));
            assertThat(MetricKnowledgeRuntime.from(missing).notices()).noneMatch(text -> text.contains("1001")
                    || text.contains("停用"));

            MetricTurnResult satisfied = service.prepareTurn(1L, 21L, List.of("warehouse:query"),
                    "还是只看上个月的库存金额", List.of(), missing.metricContext());
            assertThat(satisfied.metricContext()).containsOnlyKeys(1005L);
            assertThat(MetricKnowledgeRuntime.from(satisfied).notices()).contains("本轮未新增指标知识。");
        }
    }

    @Test
    void casualAndLowScoreWithoutExplicitTargetDoNotEmitMissingNotice() {
        rows.put(200L, row(200, "库存金额", "warehouse", 1, 1, 0, List.of()));
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result(hit(200, "库存金额", 1, 1)));
        when(rerankService.rerank(any(RerankRequest.class), any(Duration.class))).thenReturn(rerank(Map.of(200L, 0.2)));

        try (var service = service(defaultProperties())) {
            MetricTurnResult result = service.prepareTurn(1L, 22L, List.of("warehouse:query"),
                    "你好，请问你能做什么", List.of(), null);
            assertThat(result.metricContext()).isEmpty();
            assertThat(MetricKnowledgeRuntime.from(result).notices()).contains("本轮未新增指标知识。");
            assertThat(result.trace().rerankCalled()).isTrue();
        }
    }

    @Test
    void explicitTargetBelowThresholdGetsMissingDefinitionNotice() {
        rows.put(200L, row(200, "库存金额", "warehouse", 1, 1, 0, List.of()));
        when(extractor.extract(anyString(), anyString(), anyList(), any(Duration.class)))
                .thenReturn(new MetricExtraction(List.of("目标指标"), List.of(), true));
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result(hit(200, "库存金额", 1, 1)));
        when(searchService.multiSearch(anyList(), any(SearchScope.class), eq(MetricCandidate.class)))
                .thenReturn(new MultiSearchResult<>(1L, List.of(
                        new MultiSearchResult.Route<>(0, result(), null))));
        when(rerankService.rerank(any(RerankRequest.class), any(Duration.class))).thenReturn(rerank(Map.of(200L, 0.2)));

        try (var service = service(defaultProperties())) {
            MetricTurnResult result = service.prepareTurn(1L, 23L, List.of("warehouse:query"),
                    "目标指标是多少", List.of(), null);
            assertThat(result.metricContext()).isEmpty();
            assertThat(MetricKnowledgeRuntime.from(result).notices()).contains("本轮未新增指标知识。");
            assertThat(MetricKnowledgeRuntime.from(result).notices()).noneMatch(text -> text.contains("目标指标"));
        }
    }

    @Test
    void multiTargetMissingNoticeOnlyForUnsatisfiedTarget() {
        rows.put(200L, row(200, "库存金额", "warehouse", 1, 1, 0, List.of()));
        when(extractor.extract(anyString(), anyString(), anyList(), any(Duration.class)))
                .thenReturn(new MetricExtraction(List.of("库存金额", "缺失指标"), List.of(), true));
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result(hit(200, "库存金额", 1, 1)));
        when(searchService.multiSearch(anyList(), any(SearchScope.class), eq(MetricCandidate.class)))
                .thenReturn(new MultiSearchResult<>(1L, List.of(
                        new MultiSearchResult.Route<>(0, result(hit(200, "库存金额", 1, 1)), null))));
        when(rerankService.rerank(any(RerankRequest.class), any(Duration.class))).thenReturn(rerank(Map.of(200L, 0.9)));

        try (var service = service(defaultProperties())) {
            MetricTurnResult result = service.prepareTurn(1L, 27L, List.of("warehouse:query"),
                    "库存金额和缺失指标", List.of(), null);
            assertThat(result.metricContext()).containsOnlyKeys(200L);
            assertThat(MetricKnowledgeRuntime.from(result).notices()).noneMatch(text -> text.contains("缺失指标")
                    || text.contains("暂未取得可用的「库存金额」"));
        }
    }

    @Test
    void nameHintsPrioritizeMentionedLateCatalogNames() {
        List<AiMetric> names = new ArrayList<>();
        for (int id = 1001; id <= 1055; id++) {
            names.add(new AiMetric().setId((long) id).setName("指标" + id));
        }
        names.removeIf(item -> item.getId() == 1001L);
        names.add(new AiMetric().setId(1041L).setName("客户信用额度"));
        names.add(new AiMetric().setId(1046L).setName("供应商综合分"));
        names.add(new AiMetric().setId(1055L).setName("平均到货周期"));
        names.removeIf(item -> "指标1041".equals(item.getName()) || "指标1046".equals(item.getName())
                || "指标1055".equals(item.getName()));
        when(mapper.selectEnabledNameHintsAll()).thenReturn(names);
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result());
        ArgumentCaptor<List<String>> hints = ArgumentCaptor.forClass(List.class);

        try (var service = service(defaultProperties())) {
            service.prepareTurn(1L, 24L, List.of("*"),
                    "请比较客户信用额度、供应商综合分和平均到货周期", List.of(), null);
            verify(extractor).extract(anyString(), anyString(), hints.capture(), any(Duration.class));
            assertThat(hints.getValue()).hasSize(30);
            assertThat(hints.getValue().subList(0, 3)).containsExactlyInAnyOrder(
                    "客户信用额度", "供应商综合分", "平均到货周期");
        }
    }

    @Test
    void lowPermissionNameHintsOnlyComeFromAuthorizedModules() {
        when(mapper.selectEnabledNameHintsByModules(anyCollection())).thenReturn(List.of(
                new AiMetric().setId(1005L).setName("库存金额")));
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result());
        ArgumentCaptor<List<String>> hints = ArgumentCaptor.forClass(List.class);

        try (var service = service(defaultProperties())) {
            service.prepareTurn(1L, 25L, List.of("warehouse:query"), "客户信用额度是多少", List.of(), null);
            verify(extractor).extract(anyString(), anyString(), hints.capture(), any(Duration.class));
            assertThat(hints.getValue()).containsExactly("库存金额");
            verify(mapper).selectEnabledNameHintsByModules(anyCollection());
            verify(mapper, never()).selectEnabledNameHintsAll();
        }
    }

    @Test
    void prepareTimeoutReturnsWithinBudgetAndMarksStateNotReplaceable() {
        AiMetricProperties properties = new AiMetricProperties(true, "ai_metric", 10, 5f, 4f, 3f, 1f, 1, 20, 12000, 30, 3, true, 256, 200,
                new AiMetricProperties.Extractor("http://127.0.0.1:1", "qwen", 1000, 4, 32, 8192),
                new AiMetricProperties.Fusion(5, 0.5, 0.3, 0.2, 0.0, 0.7, 4), false);
        rows.put(100L, row(100, "库存周转率", "warehouse", 1, 1, 0, List.of()));
        when(mapper.selectAnyByIds(anyCollection())).thenAnswer(invocation -> {
            // 模拟同步复核阻塞并忽略中断，验证调用方总等待上限与迟到结果不发布。
            long end = System.nanoTime() + 600_000_000L;
            while (System.nanoTime() < end) {
                Thread.onSpinWait();
            }
            return List.of(rows.get(100L));
        });
        Map<Long, MetricDefinition> existing = Map.of(100L, definition(100, "库存周转率", 1));
        long started = System.nanoTime();
        try (var service = service(properties)) {
            MetricTurnResult result = service.prepareTurn(1L, 26L, List.of("warehouse:query"),
                    "库存金额", List.of(), existing);
            long elapsed = (System.nanoTime() - started) / 1_000_000;
            assertThat(elapsed).isLessThan(1000L);
            assertThat(result.metricContext()).isEmpty();
            assertThat(MetricKnowledgeRuntime.from(result).stateReplace()).isFalse();
            assertThat(MetricKnowledgeRuntime.from(result).notices()).anyMatch(text -> text.contains("超时"));
            assertThat(result.trace().warnings()).anyMatch(text -> text.contains("超过")
                    || text.contains("超时"));
        }
    }

    @Test
    void tableModeWithoutBusinessPermissionShowsPermissionNotice() {
        try (var service = service(tableModeProperties())) {
            MetricTurnResult result = service.prepareTurn(1L, 1L, List.of("ai:assistant:use"),
                    "库存", List.of(), null);
            assertThat(MetricKnowledgeRuntime.from(result).rendered().text()).contains("当前用户权限不支持完成这项查询");
            verifyNoInteractions(searchService);
        }
    }

    @Test
    void tableModeChecksCatalogWithoutExpandingUserPermissions() {
        var catalog = AuthorizedSchemaSnapshot.of("", List.of(
                new AuthorizedSchemaSnapshot.Table("stock_bill", "库存", "warehouse", false, "id"),
                new AuthorizedSchemaSnapshot.Table("sales_order", "销售", "sales", false, "id")),
                Map.of("stock_bill", List.of(new AuthorizedSchemaSnapshot.Column("id", false, true)),
                        "sales_order", List.of(new AuthorizedSchemaSnapshot.Column("id", false, true))));
        when(schemaProvider.provideFreshSnapshot(eq(List.of("*")))).thenReturn(catalog);
        var dependency = new MetricDependency("取数", List.of("stock_bill"), "读取 sales_order 表");
        rows.put(200L, row(200, "指标", "warehouse", 1, 1, 0, List.of(dependency)));
        var existing = Map.of(200L, definition(200, "指标", 1));
        try (var service = service(tableModeProperties())) {
            MetricTurnResult result = service.revalidateOnly(List.of("warehouse:query"), existing);
            assertThat(result.metricContext()).containsKey(200L);
            assertThat(MetricKnowledgeRuntime.from(result).authorizedTables()).doesNotContain("sales_order");
            assertThat(MetricKnowledgeRuntime.from(result).forAgent(MetricKnowledgeRuntime.AGENT_SQL).rendered().text())
                    .doesNotContain("sales_order");
            assertThat(MetricKnowledgeRuntime.from(result).rendered().restrictedIds()).contains(200L);
        }
    }

    @Test
    void tableModeFailsClosedWhenCatalogCannotBeRead() {
        when(schemaProvider.provideFreshSnapshot(eq(List.of("*"))))
                .thenThrow(new IllegalStateException("unavailable"));
        try (var service = service(tableModeProperties())) {
            MetricTurnResult result = service.prepareTurn(1L, 1L, List.of("warehouse:query"),
                    "库存", List.of(), null);
            assertThat(MetricKnowledgeRuntime.from(result).stateReplace()).isFalse();
            assertThat(MetricKnowledgeRuntime.from(result).notices()).anyMatch(notice -> notice.contains("无法核实"));
            verifyNoInteractions(searchService);
        }
    }

    private static AiMetricProperties tableModeProperties() {
        return new AiMetricProperties(true, "ai_metric", 10, 5f, 4f, 3f, 1f, 2, 20, 12000, 30, 3, true, 256, 5000,
                new AiMetricProperties.Extractor("http://127.0.0.1:1", "qwen", 1000, 4, 32, 8192),
                new AiMetricProperties.Fusion(5, 0.5, 0.3, 0.2, 0.0, 0.7, 4), true);
    }

    @Test
    void zeroWeightForAllRequestedRoutesPreservesHistoryAndReportsFailure() {
        rows.put(100L, row(100, "已有指标", "warehouse", 1, 1, 0, List.of()));
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result(hit(200, "候选指标", 1, 1)));
        var props = new AiMetricProperties(true, "ai_metric", 10, 5f, 4f, 3f, 1f, 2, 20, 12000, 30, 3, true, 256, 5000,
                new AiMetricProperties.Extractor("http://127.0.0.1:1", "qwen", 1000, 4, 32, 8192),
                new AiMetricProperties.Fusion(5, 0, 1, 0, 0.4, 0.6, 6), false);
        try (var service = service(props)) {
            var result = service.prepareTurn(1L, 34L, List.of("warehouse:query"), "问题",
                    List.of(), Map.of(100L, definition(100, "已有指标", 1)));
            assertThat(result.metricContext()).containsOnlyKeys(100L);
            assertThat(MetricKnowledgeRuntime.from(result).notices()).anyMatch(text -> text.contains("无法可靠计算"));
            verifyNoInteractions(rerankService);
        }
    }

    @Test
    void fusionUsesOriginalRouteRanksBeforeApplyingThreshold() {
        rows.put(200L, row(200, "库存金额", "warehouse", 1, 1, 0, List.of()));
        when(extractor.extract(anyString(), anyString(), anyList(), any(Duration.class)))
                .thenReturn(new MetricExtraction(List.of("库存金额"), List.of("库存"), true));
        when(searchService.keywordSearch(any(KeywordSearchRequest.class), any(SearchScope.class),
                eq(MetricCandidate.class))).thenReturn(result(hit(200, "库存金额", 1, 1)));
        when(searchService.multiSearch(anyList(), any(SearchScope.class), eq(MetricCandidate.class)))
                .thenReturn(new MultiSearchResult<>(1L, List.of(
                        new MultiSearchResult.Route<>(0, result(hit(200, "库存金额", 1, 2)), null),
                        new MultiSearchResult.Route<>(1, result(hit(200, "库存金额", 1, 2)), null))));
        when(rerankService.rerank(any(RerankRequest.class), any(Duration.class))).thenReturn(rerank(Map.of(200L, 0.4)));
        AiMetricProperties properties = new AiMetricProperties(true, "ai_metric", 10, 5f, 4f, 3f, 1f, 2, 20, 12000, 30, 3, true, 256, 5000,
                new AiMetricProperties.Extractor("http://127.0.0.1:1", "qwen", 1000, 4, 32, 8192),
                new AiMetricProperties.Fusion(5, 0.5, 0.3, 0.2, 0.6, 0.5, 6), false);
        try (var service = service(properties)) {
            MetricTurnResult result = service.prepareTurn(1L, 33L, List.of("warehouse:query"),
                    "库存金额", List.of(), null);
            assertThat(result.metricContext()).containsKey(200L);
            assertThat(result.trace().scores().getFirst().score()).isEqualTo(0.4);
            assertThat(result.trace().scores().getFirst().finalScore()).isCloseTo(0.742857142857,
                    org.assertj.core.data.Offset.offset(0.000001));
        }
    }

    private MetricKnowledgeService service(AiMetricProperties properties) {
        return new MetricKnowledgeService(properties, searchService, rerankService, mapper, extractor,
                schemaProvider, objectMapper);
    }

    private static AiMetricProperties defaultProperties() {
        return properties(0.70, 2, 20, 3);
    }

    private static AiMetricProperties properties(double threshold, int attempts, int batchSize, int historyTurns) {
        return new AiMetricProperties(true, "ai_metric", 10, 5f, 4f, 3f, 1f, attempts,
                batchSize, 12000, 30, historyTurns, true, 256, 5000,
                new AiMetricProperties.Extractor("http://127.0.0.1:1", "qwen", 1000, 4, 32, 8192),
                new AiMetricProperties.Fusion(5, 0.5, 0.3, 0.2, 0.0, threshold, 4), false);
    }

    private static MetricDefinition definition(long id, String name, int version) {
        return new MetricDefinition(id, name, "定义" + id, "公式" + id, List.of(), List.of("要求"),
                "件", "warehouse", 1, version);
    }

    private static AiMetric row(long id, String name, String moduleCode, int status, int version,
                                int deleted, List<MetricDependency> dependencies) {
        return new AiMetric().setId(id).setName(name).setAliases(List.of())
                .setKeywords(List.of("业务词")).setDescription("定义" + id).setFormula("公式" + id)
                .setDependencies(dependencies).setRequirements(List.of("要求")).setUnit("件")
                .setModuleCode(moduleCode).setStatus(status).setVersion(version).setDeleted(deleted);
    }

    private static SearchResult<MetricCandidate> result(SearchHit<MetricCandidate>... hits) {
        return new SearchResult<>(5L, (long) hits.length, "eq", List.of(hits));
    }

    private static SearchHit<MetricCandidate> hit(long id, String name, int version, int rank) {
        return new SearchHit<>(String.valueOf(id), 1.0 + rank, rank,
                new MetricCandidate(id, name, List.of(), List.of("业务词"), "定义" + id, version));
    }

    private static RerankResult rerank(Map<Long, Double> scores) {
        List<RerankResult.RerankScore> list = new ArrayList<>();
        int index = 0;
        for (Map.Entry<Long, Double> entry : scores.entrySet()) {
            list.add(new RerankResult.RerankScore(String.valueOf(entry.getKey()), index++, entry.getValue()));
        }
        return new RerankResult("rerank-test", list, 2);
    }
}
