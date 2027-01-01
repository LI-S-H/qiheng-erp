package com.qiheng.erp.ai.capability.knowledge.process;

import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.search.SearchService;
import com.qiheng.erp.search.domain.EmbeddingService;
import com.qiheng.erp.search.domain.VectorSearchService;
import com.qiheng.erp.search.model.MultiSearchResult;
import com.qiheng.erp.search.model.SearchHit;
import com.qiheng.erp.search.model.SearchResult;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProcessRetrievalServiceTest {

    private static final AiProcessKnowledgeProperties PROPERTIES = new AiProcessKnowledgeProperties(true,
            "ai_process_knowledge", null, null,
            new AiProcessKnowledgeProperties.Retrieval(15, 100, 5000, 5f, 4f, 2f),
            null,
            null, null, null);

    private final SearchService searchService = mock(SearchService.class);
    private final VectorSearchService vectorSearchService = mock(VectorSearchService.class);
    private final EmbeddingService embeddingService = mock(EmbeddingService.class);
    private final ProcessRerankService reranker = mock(ProcessRerankService.class);
    {
        when(reranker.score(any(), any(), anyList(), any())).thenAnswer(call -> {
            List<ProcessRerankService.Candidate> batch = call.getArgument(2);
            Map<Long, Double> scores = new LinkedHashMap<>();
            batch.forEach(item -> scores.put(item.id(), 1.0));
            return scores;
        });
    }
    private final ProcessRetrievalService service = new ProcessRetrievalService(PROPERTIES, searchService,
            vectorSearchService, embeddingService, reranker);

    private static Map<String, Object> doc(long id, String type, String name, List<String> aliases,
                                           String description, int version) {
        Map<String, Object> source = new LinkedHashMap<>();
        source.put("id", id);
        source.put("knowledgeType", type);
        source.put("name", name);
        source.put("aliases", aliases);
        source.put("description", description);
        source.put("version", version);
        source.put("status", 1);
        return source;
    }

    @SafeVarargs
    private static SearchResult<Map> result(SearchHit<Map>... hits) {
        return new SearchResult<>(10L, (long) hits.length, "eq", List.of(hits));
    }

    private static SearchHit<Map> hit(long id, Map<String, Object> source, int rank, Double score) {
        return new SearchHit<>(String.valueOf(id), score, rank, source);
    }

    @Test
    void expiredOverallBudgetSkipsSearchAndEmbeddingAndReturnsUnavailable() {
        var decision = ProcessQueryDecision.retrieve("修改采购订单的数量", List.of("采购订单"),
                List.of("修改采购订单"), false, null, "qwen3.5:2b-erp-10k", 10, 1);
        ProcessPrepareDeadline deadline = ProcessPrepareDeadline.start(1);
        long spinUntil = System.nanoTime() + 5_000_000L;
        while (System.nanoTime() < spinUntil) {
            // 等待 1ms 预算耗尽
        }
        var outcome = service.retrieve(decision, "采购订单数量怎么改", "user_turn", Map.of(), deadline);

        assertThat(outcome.unavailable()).isTrue();
        assertThat(outcome.passed()).isEmpty();
        assertThat(outcome.trace().unavailable()).isTrue();
        assertThat(outcome.warnings()).anyMatch(warning -> warning.contains("预算") || warning.contains("超时"));
        verify(searchService, org.mockito.Mockito.never()).multiSearch(anyList(), any(), any());
        verify(embeddingService, org.mockito.Mockito.never()).embed(anyList());
    }

    @Test
    void requestsAllFiveRoutesFusesWeightedRrfAndDeduplicatesExactName() {
        Map<String, Object> order = doc(1, "PROCESS", "采购订单", List.of("采购单"), "采购订单从草稿到入库完成。", 2);
        Map<String, Object> op = doc(2, "OPERATION", "修改采购订单", List.of(), "仅草稿状态可修改商品数量。", 1);
        when(searchService.multiSearch(anyList(), any(), any())).thenAnswer(invocation -> {
            List<?> requests = invocation.getArgument(0);
            assertThat(requests).hasSize(3);
            List<MultiSearchResult.Route<Map>> routes = new ArrayList<>();
            routes.add(new MultiSearchResult.Route<>(0, result(hit(1, order, 1, 12.0), hit(2, op, 2, 6.0)), null));
            routes.add(new MultiSearchResult.Route<>(1, result(hit(2, op, 1, 9.0), hit(1, order, 2, 5.0)), null));
            routes.add(new MultiSearchResult.Route<>(2, result(hit(1, order, 1, null)), null));
            return new MultiSearchResult<>(12, routes);
        });
        when(embeddingService.embed(anyList())).thenReturn(List.of(vector(1), vector(1)));
        when(vectorSearchService.<Map>vectorSearch(any(), any(), eq(Map.class))).thenReturn(
                result(hit(1, order, 1, 0.8), hit(2, op, 2, 0.6)));

        var decision = ProcessQueryDecision.retrieve("修改采购订单的数量", List.of("采购订单"),
                List.of("修改采购订单"), false, null, "qwen3.5:2b-erp-10k", 10, 1);
        var outcome = service.retrieve(decision, "采购订单数量怎么改", "user_turn", Map.of());

        assertThat(outcome.unavailable()).isFalse();
        var trace = outcome.trace();
        assertThat(trace.routes()).extracting(ProcessRetrievalTrace.RouteTrace::source)
                .containsExactly("RAW_BM25", "REWRITE_BM25", "RAW_VECTOR", "REWRITE_VECTOR", "EXACT_NAME");
        assertThat(outcome.passed()).extracting(ProcessRetrievedCandidate::id).containsExactly(1L, 2L);
        // 精确命中加 1.5 权重，采购订单多路命中排在操作之前
        assertThat(outcome.passed().getFirst().exactHit()).isTrue();
        assertThat(outcome.passed().getFirst().retrievalScore())
                .isGreaterThan(outcome.passed().get(1).retrievalScore());
        assertThat(outcome.passed().getFirst().provenances()).hasSizeGreaterThanOrEqualTo(4);
    }

    @Test
    void rejectsCandidatesWithoutRelevanceSignalAndKeepsVectorOrNameOverlapHits() {
        Map<String, Object> noise = doc(3, "PROCESS", "销售出库", List.of(), "销售出库需要核对批次。", 1);
        Map<String, Object> weakName = doc(4, "OPERATION", "审批销售订单", List.of("销售订单审核"),
                "销售订单提交后需要主管审批。", 1);
        when(searchService.multiSearch(anyList(), any(), any())).thenAnswer(invocation -> {
            List<?> requests = invocation.getArgument(0);
            List<MultiSearchResult.Route<Map>> routes = new ArrayList<>();
            for (int index = 0; index < requests.size(); index++) {
                routes.add(new MultiSearchResult.Route<>(index, result(
                        hit(3, noise, 1, 20.0), hit(4, weakName, 2, 6.0)), null));
            }
            return new MultiSearchResult<>(5, routes);
        });
        when(embeddingService.embed(anyList())).thenReturn(List.of(vector(1)));
        when(vectorSearchService.<Map>vectorSearch(any(), any(), eq(Map.class)))
                .thenReturn(result(hit(3, noise, 1, 0.2)));

        var decision = ProcessQueryDecision.retrieve("销售订单审批", List.of(),
                List.of(), false, null, "qwen3.5:2b-erp-10k", 1, 0);
        var outcome = service.retrieve(decision, "销售订单审批", "user_turn", Map.of());

        assertThat(outcome.passed()).extracting(ProcessRetrievedCandidate::id).containsExactly(4L);
        assertThat(outcome.trace().candidates()).filteredOn(c -> c.id() == 3L)
                .singleElement().extracting(ProcessRetrievalTrace.CandidateTrace::rejectedReason)
                .isEqualTo("NO_RELEVANCE_SIGNAL");
    }

    @Test
    void rehitSameVersionSkipsPassedAndVisibleNewVersionPasses() {
        Map<String, Object> same = doc(1, "PROCESS", "采购订单", List.of(), "采购订单流程。", 2);
        Map<String, Object> upgraded = doc(2, "OPERATION", "取消采购订单", List.of(), "取消采购订单规则。", 3);
        when(searchService.multiSearch(anyList(), any(), any())).thenAnswer(invocation -> {
            List<?> requests = invocation.getArgument(0);
            List<MultiSearchResult.Route<Map>> routes = new ArrayList<>();
            for (int index = 0; index < requests.size(); index++) {
                routes.add(new MultiSearchResult.Route<>(index, result(
                        hit(1, same, 1, 10.0), hit(2, upgraded, 2, 8.0)), null));
            }
            return new MultiSearchResult<>(5, routes);
        });
        when(embeddingService.embed(anyList())).thenReturn(List.of(vector(1)));
        when(vectorSearchService.<Map>vectorSearch(any(), any(), eq(Map.class))).thenReturn(result());

        var decision = ProcessQueryDecision.retrieve("取消采购订单", List.of("采购订单"),
                List.of("取消采购订单"), false, null, "qwen3.5:2b-erp-10k", 1, 0);
        var outcome = service.retrieve(decision, "取消采购订单", "user_turn", Map.of(1L, 2, 2L, 2));

        assertThat(outcome.trace().candidates()).extracting(c -> c.id()).contains(1L, 2L);
        var one = new AiProcessKnowledgeProperties(true, "ai_process_knowledge", null, null,
                PROPERTIES.retrieval(), new AiProcessKnowledgeProperties.Fusion(
                        60, 1.0, 1.0, 0.8, 0.8, 1.5, 0.45, 0.25, 1, 0.5, 0.75, 15, 5), null, null, null);
        var limited = new ProcessRetrievalService(one, searchService, vectorSearchService, embeddingService, reranker)
                .retrieve(decision, "取消采购订单", "user_turn", Map.of(1L, 2));
        assertThat(limited.passed()).isEmpty();
        assertThat(limited.rehitIds()).containsExactly(1L);
        when(reranker.score(any(), any(), anyList(), any())).thenReturn(Map.of(1L, 0.8, 2L, 1.0));
        var reversed = service.retrieve(decision, "取消采购订单", "user_turn", Map.of());
        assertThat(reversed.passed()).extracting(ProcessRetrievedCandidate::id).containsExactly(2L, 1L);

        when(reranker.score(any(), any(), anyList(), any())).thenReturn(Map.of(1L, 0.05, 2L, 1.0));
        var reranked = service.retrieve(decision, "取消采购订单", "user_turn", Map.of());
        assertThat(reranked.passed()).extracting(ProcessRetrievedCandidate::id).containsExactly(2L);
        assertThat(reranked.trace().candidates().getFirst().rejectedReason()).isEqualTo("BELOW_ABSOLUTE_THRESHOLD");
        when(reranker.score(any(), any(), anyList(), any())).thenThrow(new IllegalStateException("模型超时"));
        var failed = service.retrieve(decision, "取消采购订单", "user_turn", Map.of());
        assertThat(failed.unavailable()).isTrue();
        assertThat(failed.passed()).isEmpty();
        assertThat(outcome.rehitIds()).containsExactly(1L);
        assertThat(outcome.passed()).extracting(ProcessRetrievedCandidate::id).containsExactly(2L);
    }

    @Test
    void degradesSingleRouteAndMarksUnavailableWhenAllRoutesFail() {
        when(searchService.multiSearch(any(), any(), any())).thenReturn(new MultiSearchResult<>(3,
                List.of(new MultiSearchResult.Route<>(0, null, "ES 关键词超时"))));
        when(embeddingService.embed(anyList())).thenReturn(List.of(vector(1)));
        when(vectorSearchService.<Map>vectorSearch(any(), any(), eq(Map.class)))
                .thenThrow(new IllegalStateException("ES 向量超时"));
        var decision = ProcessQueryDecision.retrieve("采购订单怎么取消", List.of(), List.of(), false, null,
                "qwen3.5:2b-erp-10k", 1, 0);
        var outcome = service.retrieve(decision, "采购订单怎么取消", "user_turn", Map.of());
        assertThat(outcome.unavailable()).isTrue();
        assertThat(outcome.passed()).isEmpty();
        assertThat(outcome.warnings()).anyMatch(w -> w.contains("暂不可用"));

        // 单路失败但其余路成功时仍正常返回
        Map<String, Object> order = doc(1, "PROCESS", "采购订单", List.of(), "采购订单流程。", 1);
        when(searchService.multiSearch(any(), any(), any())).thenReturn(new MultiSearchResult<>(3,
                List.of(new MultiSearchResult.Route<>(0, null, "ES 关键词超时"))));
        when(vectorSearchService.<Map>vectorSearch(any(), any(), eq(Map.class)))
                .thenReturn(result(hit(1, order, 1, 0.9)));
        var partial = service.retrieve(decision, "采购订单怎么取消", "user_turn", Map.of());
        assertThat(partial.unavailable()).isFalse();
        assertThat(partial.warnings()).anyMatch(w -> w.contains("RAW_BM25"));
        assertThat(partial.passed()).extracting(ProcessRetrievedCandidate::id).containsExactly(1L);
    }

    @Test
    void skipsRewriteRoutesWhenRewriteEqualsQuestionAndHonorsNoRetrieval() {
        when(searchService.multiSearch(anyList(), any(), any())).thenAnswer(invocation -> {
            List<?> requests = invocation.getArgument(0);
            assertThat(requests).hasSize(1);
            List<MultiSearchResult.Route<Map>> routes = new ArrayList<>();
            for (int index = 0; index < requests.size(); index++) {
                routes.add(new MultiSearchResult.Route<>(index, result(), null));
            }
            return new MultiSearchResult<>(2, routes);
        });
        when(embeddingService.embed(anyList())).thenReturn(List.of(vector(1)));
        when(vectorSearchService.<Map>vectorSearch(any(), any(), eq(Map.class))).thenReturn(result());
        var decision = ProcessQueryDecision.retrieve("采购订单怎么取消", List.of(), List.of(), false, null,
                "qwen3.5:2b-erp-10k", 1, 0);
        var outcome = service.retrieve(decision, "采购订单怎么取消", "user_turn", Map.of());
        assertThat(outcome.trace().routes()).extracting(ProcessRetrievalTrace.RouteTrace::source)
                .containsExactly("RAW_BM25", "RAW_VECTOR");

        var skip = ProcessQueryDecision.noRetrieval("qwen3.5:2b-erp-10k", 1, 0);
        var skipped = service.retrieve(skip, "查昨天销售额", "user_turn", Map.of());
        assertThat(skipped.passed()).isEmpty();
        assertThat(skipped.trace().needRetrieval()).isFalse();
        verify(searchService).multiSearch(anyList(), any(), any());
    }

    @Test
    void embeddingFailureDegradesVectorRoutesWithoutHidingKeywordHits() {
        Map<String, Object> order = doc(1, "PROCESS", "采购订单", List.of(), "采购订单流程。", 1);
        when(searchService.multiSearch(anyList(), any(), any())).thenAnswer(invocation -> {
            List<?> requests = invocation.getArgument(0);
            List<MultiSearchResult.Route<Map>> routes = new ArrayList<>();
            for (int index = 0; index < requests.size(); index++) {
                routes.add(new MultiSearchResult.Route<>(index, result(hit(1, order, 1, 10.0)), null));
            }
            return new MultiSearchResult<>(2, routes);
        });
        when(embeddingService.embed(anyList())).thenThrow(new IllegalStateException("Ollama down"));
        var decision = ProcessQueryDecision.retrieve("采购订单", List.of("采购订单"), List.of(), false, null,
                "qwen3.5:2b-erp-10k", 1, 0);
        var outcome = service.retrieve(decision, "采购订单", "user_turn", Map.of());
        assertThat(outcome.unavailable()).isFalse();
        assertThat(outcome.passed()).extracting(ProcessRetrievedCandidate::id).containsExactly(1L);
        assertThat(outcome.warnings()).anyMatch(w -> w.contains("RAW_VECTOR"));
    }

    @Test
    void e4RejectsWeakFirstHitAndDoesNotBackfillVisibleTopThree() {
        var hits = new ArrayList<SearchHit<Map>>();
        for (long id = 1; id <= 5; id++) {
            var source = doc(id, "OPERATION", "采购订单" + id, List.of(), "采购订单规则", 1);
            hits.add(hit(id, source, (int) id, 10.0 - id));
        }
        var response = new SearchResult<Map>(10L, 5L, "eq", hits);
        when(searchService.<Map>multiSearch(anyList(), any(), eq(Map.class))).thenReturn(new MultiSearchResult<>(1,
                List.of(new MultiSearchResult.Route<>(0, response, null))));
        when(embeddingService.embed(anyList())).thenThrow(new IllegalStateException("向量不可用"));
        when(reranker.score(any(), any(), anyList(), any())).thenReturn(
                Map.of(1L, 0.3, 2L, 0.8, 3L, 0.8, 4L, 0.8, 5L, 0.8));
        var decision = ProcessQueryDecision.retrieve("采购订单", List.of(), List.of(), false, null,
                PROPERTIES.llm().model(), 1, 0);
        var result = service.retrieve(decision, "采购订单", "user_turn", Map.of(2L, 1));
        // 第一名综合分为 0.65，旧配置可入选。第二名已展示，仍占据一个名额。
        assertThat(result.trace().candidates().getFirst().rejectedReason()).isEqualTo("BELOW_ABSOLUTE_THRESHOLD");
        assertThat(result.rehitIds()).containsExactly(2L);
        assertThat(result.passed()).extracting(ProcessRetrievedCandidate::id).containsExactly(3L, 4L);
        assertThat(result.trace().candidates().getLast().rejectedReason()).isEqualTo("OUTSIDE_TOP_K");
    }

    @Test
    void includesExactlyThresholdButRejectsNextHigherCutoff() {
        var doc = doc(1, "PROCESS", "采购订单", List.of(), "采购订单流程。", 1);
        when(searchService.<Map>multiSearch(anyList(), any(), eq(Map.class))).thenReturn(new MultiSearchResult<>(2,
                List.of(new MultiSearchResult.Route<>(0, result(hit(1, doc, 1, 10.0)), null))));
        when(embeddingService.embed(anyList())).thenThrow(new IllegalStateException("向量不可用"));
        when(reranker.score(any(), any(), anyList(), any())).thenReturn(Map.of(1L, 0.3));
        var decision = ProcessQueryDecision.retrieve("采购订单", List.of(), List.of(), false, null,
                PROPERTIES.llm().model(), 1, 0);
        // 仅 BM25 成功，第一名归一化为 1。两种分数各占一半，使综合分精确落在边界。
        for (double threshold : List.of(0.65, Math.nextUp(0.65))) {
            var config = new AiProcessKnowledgeProperties(true, "ai_process_knowledge", null, null,
                    PROPERTIES.retrieval(), new AiProcessKnowledgeProperties.Fusion(
                    60, 1.0, 1.0, 0.8, 0.8, 1.5, 0.45, 0.25, 4, 0.5, threshold, 15, 5), null, null, null);
            var result = new ProcessRetrievalService(config, searchService, vectorSearchService,
                    embeddingService, reranker).retrieve(decision, "采购订单", "user_turn", Map.of());
            assertThat(result.trace().candidates().getFirst().finalScore()).isEqualTo(0.65);
            assertThat(result.passed()).hasSize(threshold == 0.65 ? 1 : 0);
        }
    }

    private static float[] vector(int seed) {
        float[] values = new float[1024];
        for (int index = 0; index < values.length; index++) {
            values[index] = index == seed % 1024 ? 1f : 0.001f;
        }
        return values;
    }
}
