package com.qiheng.erp.ai.capability.knowledge.domain;

import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.search.KeywordSearchRequest;
import com.qiheng.erp.search.SearchService;
import com.qiheng.erp.search.domain.EmbeddingService;
import com.qiheng.erp.search.domain.VectorSearchRequest;
import com.qiheng.erp.search.domain.VectorSearchService;
import com.qiheng.erp.search.model.MultiSearchResult;
import com.qiheng.erp.search.model.SearchHit;
import com.qiheng.erp.search.model.SearchRequestSpec;
import com.qiheng.erp.search.model.SearchResult;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DomainRetrievalServiceTest {

    private AiDomainKnowledgeProperties properties(AiDomainKnowledgeProperties.Fusion fusion) {
        return new AiDomainKnowledgeProperties(true, "ai_domain_knowledge",
                new AiDomainKnowledgeProperties.Embedding("qwen3-embedding:0.6b", 1024, 8,
                        "http://127.0.0.1:11434", 5000),
                new AiDomainKnowledgeProperties.Chunking("domain-v1", 2000, 512, 64, 2),
                new AiDomainKnowledgeProperties.Query(2, 1500),
                new AiDomainKnowledgeProperties.Retrieval(15, 100, 5000),
                fusion,
                new AiDomainKnowledgeProperties.Llm("qwen3.5:2b-erp-10k", 10240, false, 0,
                        "http://127.0.0.1:11434", 5000, 1024),
                new AiDomainKnowledgeProperties.Rerank(15, 8500, 1024, 716, 1),
                new AiDomainKnowledgeProperties.Parent(0.70, 400),
                new AiDomainKnowledgeProperties.Context(17000, 2000, 6000),
                new AiDomainKnowledgeProperties.Sync(300));
    }

    private Map<String, Object> doc(long chunkId, long documentId, Long parentId, String content) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("chunkId", chunkId);
        map.put("documentId", documentId);
        map.put("parentId", parentId);
        map.put("content", content);
        map.put("contentHash", com.qiheng.erp.search.domain.KnowledgeTextUtils.sha256(content));
        map.put("domain", "warehouse");
        map.put("status", 1);
        map.put("embeddingModel", "qwen3-embedding:0.6b");
        return map;
    }

    private SearchResult<Map> result(long took, Object... rankAndDocs) {
        List<SearchHit<Map>> hits = new ArrayList<>();
        for (int index = 0; index < rankAndDocs.length; index += 2) {
            long id = ((Number) rankAndDocs[index]).longValue();
            @SuppressWarnings("unchecked")
            Map<String, Object> source = (Map<String, Object>) rankAndDocs[index + 1];
            hits.add(new SearchHit<>(String.valueOf(id), 1.0, index / 2 + 1, source));
        }
        return new SearchResult<>(took, (long) hits.size(), "eq", hits);
    }

    private MultiSearchResult<Map> multi(MultiSearchResult.Route<Map>... routes) {
        return new MultiSearchResult<>(5L, List.of(routes));
    }

    private MultiSearchResult.Route<Map> route(int index, SearchResult<Map> result, String error) {
        return new MultiSearchResult.Route<>(index, result, error);
    }

    private EmbeddingService embeddings(List<String> captured) {
        AtomicInteger calls = new AtomicInteger();
        return new EmbeddingService() {
            @Override
            public String model() {
                return "qwen3-embedding:0.6b";
            }

            @Override
            public int dimensions() {
                return 4;
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                calls.incrementAndGet();
                if (captured != null) {
                    captured.addAll(texts);
                }
                List<float[]> vectors = new ArrayList<>();
                for (String ignored : texts) {
                    vectors.add(new float[]{1, 0, 0, 0});
                }
                return vectors;
            }
        };
    }

    @Test
    void fourRoutesMergeRrfDedupeRehitAndThresholdExample() {
        var properties = properties(new AiDomainKnowledgeProperties.Fusion(5, 0.2, 0.3, 0.2, 0.3, 0.4, 0.60, 5));
        SearchService search = mock(SearchService.class);
        VectorSearchService vectors = mock(VectorSearchService.class);
        DomainRerankService rerank = mock(DomainRerankService.class);
        List<String> embedded = new ArrayList<>();
        Map<String, Object> d301 = doc(301, 1, 201L, "采购退货预占");
        Map<String, Object> d401 = doc(401, 1, 202L, "在途库存");
        Map<String, Object> d403 = doc(403, 1, 202L, "库存积压原因");
        Map<String, Object> d501 = doc(501, 1, null, "独立知识点");
        Map<String, Object> d601 = doc(601, 1, null, "改写命中");
        Map<String, Object> d701 = doc(701, 1, null, "低分候选");
        when(search.multiSearch(anyList(), any(), eq(Map.class))).thenReturn(multi(
                route(0, result(3, 301L, d301, 401L, d401), null),
                route(1, result(4, 601L, d601), null)));
        when(vectors.vectorSearch(any(), any(), eq(Map.class))).thenReturn(
                result(6, 403L, d403, 301L, d301, 501L, d501),
                result(7, 701L, d701, 403L, d403));
        when(rerank.score(anyString(), any(), anyList(), any(Duration.class))).thenReturn(
                new DomainRerankResult(Map.of(301L, 1.0, 401L, 1.0, 501L, 1.0, 403L, 0.9, 601L, 0.8, 701L, 0.25), List.of(), List.of(),
                        List.of(), false, false, "qwen3.5:2b-erp-10k", 10));
        var service = new DomainRetrievalService(properties, search, vectors, embeddings(embedded), rerank);
        DomainQueryDecision decision = DomainQueryDecision.retrieve("改写后的库存积压查询", false, null,
                "qwen3.5:2b-erp-10k", 5);
        var outcome = service.retrieve(decision, "仓库为什么积压", "user_turn", Set.of(201L, 401L, 501L), 2, 1);

        assertThat(outcome.unavailable()).isFalse();
        assertThat(outcome.rehitIds()).containsExactlyInAnyOrder(301L, 401L, 501L);
        assertThat(outcome.trace().routes()).hasSize(4);
        assertThat(embedded).containsExactly("仓库为什么积压", "改写后的库存积压查询");
        assertThat(outcome.trace().candidates()).hasSize(6);
        assertThat(outcome.trace().candidates().get(0).id()).isEqualTo(403L);
        assertThat(outcome.trace().candidates().get(0).retrievalScore()).isCloseTo(0.5571428571428572,
                org.assertj.core.data.Offset.offset(1e-9));
        assertThat(outcome.trace().scores()).hasSize(6);
        var passed403 = outcome.trace().scores().stream().filter(score -> score.id() == 403L).findFirst()
                .orElseThrow();
        assertThat(passed403.modelScore()).isEqualTo(0.9);
        assertThat(passed403.finalScore()).isCloseTo(0.4 * 0.5571428571428572 + 0.6 * 0.9,
                org.assertj.core.data.Offset.offset(1e-9));
        assertThat(passed403.passed()).isTrue();
        assertThat(outcome.passedIds()).containsExactly(403L);
        assertThat(outcome.trace().scores().stream().filter(score -> !score.passed()))
                .extracting(DomainRetrievalTrace.ScoredTrace::reason)
                .containsOnly("BELOW_THRESHOLD");
        // 0.4*0.8 + 0.6*0.7 = 0.74 示例
        assertThat(0.4 * 0.8 + 0.6 * 0.7).isCloseTo(0.74, org.assertj.core.data.Offset.offset(1e-9));
    }

    @Test
    void identicalQueryUsesRawTwoRoutesAndFailedRouteIsExcludedFromDenominator() {
        var properties = properties(new AiDomainKnowledgeProperties.Fusion(5, 0.2, 0.3, 0.2, 0.3, 0.4, 0.60, 5));
        SearchService search = mock(SearchService.class);
        VectorSearchService vectors = mock(VectorSearchService.class);
        DomainRerankService rerank = mock(DomainRerankService.class);
        ArgumentCaptor<List<? extends SearchRequestSpec>> requests = ArgumentCaptor.forClass(List.class);
        when(search.multiSearch(requests.capture(), any(), eq(Map.class))).thenReturn(
                multi(route(0, null, "ES unavailable")));
        List<String> embedded = new ArrayList<>();
        Map<String, Object> d501 = doc(501, 1, null, "独立知识点");
        when(vectors.vectorSearch(any(), any(), eq(Map.class))).thenReturn(result(4, 501L, d501));
        when(rerank.score(anyString(), any(), anyList(), any(Duration.class))).thenReturn(
                new DomainRerankResult(Map.of(501L, 0.7), List.of(), List.of(), List.of(), false, false, "m", 1));
        var service = new DomainRetrievalService(properties, search, vectors, embeddings(embedded), rerank);
        DomainQueryDecision decision = DomainQueryDecision.retrieve("仓库为什么积压", false, null, "m", 2);
        var outcome = service.retrieve(decision, "仓库为什么积压", "tool", Set.of(), 0, 0);
        assertThat(requests.getValue()).hasSize(1);
        assertThat(((KeywordSearchRequest) requests.getValue().getFirst()).query()).isEqualTo("仓库为什么积压");
        assertThat(embedded).containsExactly("仓库为什么积压");
        verify(vectors, times(1)).vectorSearch(any(), any(), eq(Map.class));
        assertThat(outcome.warnings()).anyMatch(warning -> warning.contains("RAW_BM25"));
        // 仅 RAW_VECTOR 成功，归一化检索分 = 0.3/(5+1) / (0.3/6) = 1.0
        assertThat(outcome.trace().scores().getFirst().retrievalScore()).isCloseTo(1.0,
                org.assertj.core.data.Offset.offset(1e-9));
        assertThat(outcome.trace().scores().getFirst().finalScore()).isCloseTo(0.4 * 1.0 + 0.6 * 0.7,
                org.assertj.core.data.Offset.offset(1e-9));
        assertThat(outcome.passedIds()).containsExactly(501L);
    }

    @Test
    void allRoutesFailedAndRerankAllFailedAndMissingScoreAreDistinctDegradations() {
        var properties = properties(new AiDomainKnowledgeProperties.Fusion(5, 0.2, 0.3, 0.2, 0.3, 0.4, 0.60, 5));
        SearchService search = mock(SearchService.class);
        VectorSearchService vectors = mock(VectorSearchService.class);
        DomainRerankService rerank = mock(DomainRerankService.class);
        when(search.multiSearch(anyList(), any(), eq(Map.class))).thenReturn(
                multi(route(0, null, "bm25 down")));
        EmbeddingService failingEmbed = new EmbeddingService() {
            @Override
            public String model() {
                return "m";
            }

            @Override
            public int dimensions() {
                return 4;
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                throw new IllegalStateException("embedding down");
            }
        };
        var service = new DomainRetrievalService(properties, search, vectors, failingEmbed, rerank);
        DomainQueryDecision decision = DomainQueryDecision.retrieve("查询", false, null, "m", 1);
        var unavailable = service.retrieve(decision, "问题", "user_turn", Set.of(), 0, 0);
        assertThat(unavailable.unavailable()).isTrue();
        assertThat(unavailable.trace().allRoutesFailed()).isTrue();
        assertThat(unavailable.passedIds()).isEmpty();
        assertThat(unavailable.warnings()).anyMatch(warning -> warning.contains("暂不可用"));

        // 正常四路但评分全失败：不把新知识当可信，提示可重试
        Map<String, Object> d1 = doc(1, 1, null, "正文一");
        Map<String, Object> d2 = doc(2, 1, null, "正文二");
        SearchService search2 = mock(SearchService.class);
        VectorSearchService vectors2 = mock(VectorSearchService.class);
        when(search2.multiSearch(anyList(), any(), eq(Map.class))).thenReturn(
                multi(route(0, result(1, 1L, d1), null)));
        when(vectors2.vectorSearch(any(), any(), eq(Map.class))).thenReturn(result(1, 2L, d2));
        // rewrite same so only two routes; rerank fails all
        DomainRerankService rerankAllFail = mock(DomainRerankService.class);
        when(rerankAllFail.score(anyString(), any(), anyList(), any(Duration.class))).thenReturn(
                new DomainRerankResult(Map.of(), List.of(1L, 2L), List.of("timeout"),
                        List.of(new DomainRerankResult.BatchTrace(1, List.of(1L, 2L), 100, false, "timeout", 5)),
                        true, false, "m", 5));
        var service2 = new DomainRetrievalService(properties, search2, vectors2, embeddings(null), rerankAllFail);
        var allFail = service2.retrieve(decision, "同问", "user_turn", Set.of(), 0, 0);
        assertThat(allFail.rerankAllFailed()).isTrue();
        assertThat(allFail.passedIds()).isEmpty();
        assertThat(allFail.trace().scores()).allMatch(score -> score.modelScore() == null
                && !score.passed() && "RERANK_UNAVAILABLE".equals(score.reason()));
        assertThat(allFail.warnings()).anyMatch(warning -> warning.contains("重试") || warning.contains("评分暂不可用"));

        // 部分缺分：成功分保留，缺分不按满分，未通过
        DomainRerankService partial = mock(DomainRerankService.class);
        when(partial.score(anyString(), any(), anyList(), any(Duration.class))).thenReturn(
                new DomainRerankResult(Map.of(2L, 0.95), List.of(1L), List.of("batch failed"),
                        List.of(new DomainRerankResult.BatchTrace(1, List.of(1L), 100, false, "failed", 1),
                                new DomainRerankResult.BatchTrace(2, List.of(2L), 100, true, null, 1)),
                        false, true, "m", 2));
        var service3 = new DomainRetrievalService(properties, search2, vectors2, embeddings(null), partial);
        var partialResult = service3.retrieve(decision, "同问", "user_turn", Set.of(), 0, 0);
        assertThat(partialResult.passedIds()).containsExactlyInAnyOrder(2L);
        assertThat(partialResult.trace().scores().stream().filter(score -> score.id() == 1L).findFirst()
                .orElseThrow().reason()).isEqualTo("MISSING_SCORE");
        assertThat(partialResult.warnings()).anyMatch(warning -> warning.contains("部分候选评分失败"));
    }

    @Test
    void tieBreakUsesRawBestRankThenChunkIdAndNoRetrievalSkipsAllRoutes() {
        var properties = properties(new AiDomainKnowledgeProperties.Fusion(5, 0.3, 0.3, 0.0, 0.0, 0.4, 0.60, 5));
        SearchService search = mock(SearchService.class);
        VectorSearchService vectors = mock(VectorSearchService.class);
        DomainRerankService rerank = mock(DomainRerankService.class);
        Map<String, Object> d20 = doc(20, 1, null, "候选二十");
        Map<String, Object> d10 = doc(10, 1, null, "候选十");
        when(search.multiSearch(anyList(), any(), eq(Map.class))).thenReturn(
                multi(route(0, result(1, 20L, d20), null)));
        when(vectors.vectorSearch(any(), any(), eq(Map.class))).thenReturn(result(1, 10L, d10));
        when(rerank.score(anyString(), any(), anyList(), any(Duration.class))).thenReturn(
                new DomainRerankResult(Map.of(10L, 0.5, 20L, 0.5), List.of(), List.of(), List.of(), false, false,
                        "m", 1));
        var service = new DomainRetrievalService(properties, search, vectors, embeddings(null), rerank);
        DomainQueryDecision decision = DomainQueryDecision.retrieve("同问题", false, null, "m", 1);
        var result = service.retrieve(decision, "同问题", "user_turn", Set.of(), 0, 0);
        assertThat(result.trace().candidates()).extracting(DomainRetrievalTrace.CandidateTrace::id)
                .containsExactly(10L, 20L);
        // 无需检索：不调用任何检索器
        SearchService untouched = mock(SearchService.class);
        var noRetrieval = new DomainRetrievalService(properties, untouched, mock(VectorSearchService.class),
                embeddings(null), mock(DomainRerankService.class)).retrieve(
                DomainQueryDecision.noRetrieval("m", 1), "查昨天销售额", "user_turn", Set.of(), 0, 0);
        assertThat(noRetrieval.trace().needRetrieval()).isFalse();
        verify(untouched, never()).multiSearch(anyList(), any(), eq(Map.class));
    }
}
