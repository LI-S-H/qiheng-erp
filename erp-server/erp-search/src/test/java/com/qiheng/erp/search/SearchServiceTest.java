package com.qiheng.erp.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.MsearchRequest;
import co.elastic.clients.elasticsearch.core.MsearchResponse;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.msearch.MultiSearchItem;
import co.elastic.clients.elasticsearch.core.msearch.MultiSearchResponseItem;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.elasticsearch.core.search.TotalHitsRelation;
import com.qiheng.erp.search.config.SearchProperties;
import com.qiheng.erp.search.model.MultiSearchResult;
import com.qiheng.erp.search.model.SearchRequestSpec;
import com.qiheng.erp.search.model.SearchResult;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.io.IOException;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

/** 不依赖外部 ES 的公共检索请求构造、默认值与 _msearch 映射单测。 */
class SearchServiceTest {

    record Doc(long id, String name, int version) {
    }

    @Test
    void nativeQueryNeedsNoFieldsAndUsesConfiguredDefaultTimeoutAndTopK() throws Exception {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        SearchProperties properties = properties(7, 20, 4321, List.of("id", "name", "moduleCode", "status"));
        SearchResponse<Doc> response = SearchResponse.of(b -> b
                .took(17)
                .timedOut(false)
                .shards(s -> s.total(1).successful(1).failed(0).skipped(0).failures(List.of()))
                .hits(h -> h.total(t -> t.value(2).relation(TotalHitsRelation.Eq))
                        .hits(List.of(
                                Hit.of(x -> x.index("ai_metric").id("1001").score(2.5)
                                        .source(new Doc(1001L, "库存周转率", 1))),
                                Hit.of(x -> x.index("ai_metric").id("1002")
                                        .source(new Doc(1002L, "库存金额", 1)))))));
        when(client.search(any(SearchRequest.class), eq(Doc.class))).thenReturn(response);
        SearchService service = new SearchService(client, properties);
        Query nativeQuery = Query.of(q -> q.match(m -> m.field("name").query("库存")));
        KeywordSearchRequest request = KeywordSearchRequest.builder()
                .index("ai_metric").nativeQuery(nativeQuery)
                .filter(SearchFilters.eq("status", 1))
                .sourceFields(List.of("id", "name")).topK(0).build();

        SearchResult<Doc> result = service.keywordSearch(request,
                SearchScope.forModules("moduleCode", List.of("warehouse"), false), Doc.class);

        assertThat(result.tookMillis()).isEqualTo(17L);
        assertThat(result.totalHits()).isEqualTo(2L);
        assertThat(result.totalHitsRelation()).isEqualTo("eq");
        assertThat(result.hits()).extracting(h -> h.id()).containsExactly("1001", "1002");
        assertThat(result.hits()).extracting(h -> h.rank()).containsExactly(1, 2);
        assertThat(result.hits().getFirst().score()).isEqualTo(2.5);
        assertThat(result.hits().get(1).score()).isNull();
        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(client).search(captor.capture(), eq(Doc.class));
        SearchRequest sent = captor.getValue();
        assertThat(sent.index()).containsExactly("ai_metric");
        assertThat(sent.size()).isEqualTo(7);
        assertThat(sent.timeout()).isEqualTo("4321ms");
        assertThat(sent.source()).isNotNull();
        assertThat(sent.source().filter()).isNotNull();
        assertThat(sent.source().filter().includes()).containsExactly("id", "name");
        assertThat(sent.query().bool().must()).hasSize(1);
        // 业务过滤与授权过滤都位于最外层 bool.filter，授权 terms 条件不能被业务条件覆盖。
        assertThat(sent.query().bool().filter()).hasSize(2);
        assertThat(sent.query().bool().filter()).anyMatch(Query::isTerm);
        assertThat(sent.query().bool().filter())
                .anyMatch(filter -> filter.isTerms() && "moduleCode".equals(filter.terms().field()));
    }

    @Test
    void exactNativeQueryNeedsNoFieldsOrValuesAndRejectsMixingWithFields() throws Exception {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        SearchService service = new SearchService(client, properties(10, 20, 3000,
                List.of("id", "name", "status")));
        SearchResponse<Doc> response = emptyResponse();
        when(client.search(any(SearchRequest.class), eq(Doc.class))).thenReturn(response);
        Query nativeQuery = SearchFilters.eq("id", 1001L);
        ExactSearchRequest request = ExactSearchRequest.builder()
                .index("ai_metric").nativeQuery(nativeQuery).timeoutMillis(750L).build();

        SearchResult<Doc> result = service.exactSearch(request, SearchScope.unrestricted(), Doc.class);

        assertThat(result.hits()).isEmpty();
        ArgumentCaptor<SearchRequest> captor = ArgumentCaptor.forClass(SearchRequest.class);
        verify(client).search(captor.capture(), eq(Doc.class));
        SearchRequest sent = captor.getValue();
        assertThat(sent.timeout()).isEqualTo("750ms");
        assertThat(sent.source()).isNull();

        assertThatThrownBy(() -> service.exactSearch(ExactSearchRequest.builder()
                .index("ai_metric").nativeQuery(nativeQuery).fields("name.keyword").build(),
                SearchScope.unrestricted(), Doc.class))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("nativeQuery");
        assertThatThrownBy(() -> service.keywordSearch(KeywordSearchRequest.builder()
                .index("ai_metric").nativeQuery(nativeQuery).query("库存").build(),
                SearchScope.unrestricted(), Doc.class))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("nativeQuery");
        assertThatThrownBy(() -> service.keywordSearch(KeywordSearchRequest.builder()
                .index("ai_metric").nativeQuery(nativeQuery).field("name", 1f).build(),
                SearchScope.unrestricted(), Doc.class))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("nativeQuery");
    }

    @Test
    void validatesTimeoutRangeAndMaxMsearchRoutesBeforeCallingEs() throws Exception {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        SearchService service = new SearchService(client, properties(10, 20, 3000,
                List.of("id", "name", "status")));
        KeywordSearchRequest nativeRequest = KeywordSearchRequest.builder()
                .index("ai_metric").nativeQuery(SearchFilters.eq("id", 1L)).build();
        assertThatThrownBy(() -> service.keywordSearch(KeywordSearchRequest.builder()
                .index("ai_metric").nativeQuery(SearchFilters.eq("id", 1L)).timeoutMillis(0L).build(),
                SearchScope.unrestricted(), Doc.class))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("超时");
        assertThatThrownBy(() -> service.keywordSearch(KeywordSearchRequest.builder()
                .index("ai_metric").nativeQuery(SearchFilters.eq("id", 1L)).timeoutMillis(600_001L).build(),
                SearchScope.unrestricted(), Doc.class))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("超时");
        assertThatThrownBy(() -> service.multiSearch(List.of(), SearchScope.unrestricted(), Doc.class))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("不能为空");
        List<SearchRequestSpec> tooMany = java.util.Collections.nCopies(6, nativeRequest);
        assertThatThrownBy(() -> service.multiSearch(tooMany, SearchScope.unrestricted(), Doc.class))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("超过上限");
        verifyNoInteractions(client);
    }

    @Test
    void validatesFieldsFailClosedWhenIndexHasNoConfiguredFields() throws Exception {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        SearchProperties properties = new SearchProperties("http://127.0.0.1:1", null, null,
                100, 3000, 10, 20, 5, List.of("ai_metric"), Map.of());
        SearchService service = new SearchService(client, properties);

        assertThatThrownBy(() -> service.keywordSearch(KeywordSearchRequest.builder()
                .index("ai_metric").query("库存").field("name", 1f).build(),
                SearchScope.unrestricted(), Doc.class))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("未配置允许字段");
        assertThatThrownBy(() -> service.exactSearch(ExactSearchRequest.builder()
                .index("ai_metric").fields("name.keyword").value("库存金额").build(),
                SearchScope.unrestricted(), Doc.class))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("未配置允许字段");
        verifyNoInteractions(client);
    }

    @Test
    void msearchKeepsRequestOrderAndMarksPartialFailureSeparately() throws Exception {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        SearchService service = new SearchService(client, properties(10, 20, 3000,
                List.of("id", "name", "status")));
        MultiSearchResponseItem<Doc> first = resultItem(new Doc(1001L, "库存周转率", 1), 3L);
        MultiSearchResponseItem<Doc> failed = MultiSearchResponseItem.of(b -> b
                .failure(f -> f.status(503).error(e -> e.type("search_phase_execution_exception").reason("boom"))));
        MultiSearchResponseItem<Doc> third = resultItem(new Doc(1003L, "订单履约率", 2), 1L);
        MsearchResponse<Doc> response = MsearchResponse.of(b -> b.took(42).responses(List.of(first, failed, third)));
        when(client.msearch(any(MsearchRequest.class), eq(Doc.class))).thenReturn(response);
        SearchRequestSpec request1 = KeywordSearchRequest.builder()
                .index("ai_metric").nativeQuery(SearchFilters.eq("id", 1L)).build();
        SearchRequestSpec request2 = ExactSearchRequest.builder()
                .index("ai_metric").nativeQuery(SearchFilters.eq("id", 2L)).build();
        SearchRequestSpec request3 = KeywordSearchRequest.builder()
                .index("ai_metric").nativeQuery(SearchFilters.eq("id", 3L)).build();

        MultiSearchResult<Doc> result = service.multiSearch(List.of(request1, request2, request3),
                SearchScope.unrestricted(), Doc.class);

        assertThat(result.tookMillis()).isEqualTo(42L);
        assertThat(result.routes()).hasSize(3);
        assertThat(result.routes()).extracting(MultiSearchResult.Route::index).containsExactly(0, 1, 2);
        assertThat(result.routes().get(0).failed()).isFalse();
        assertThat(result.routes().get(0).result().hits()).extracting(h -> h.source().id()).containsExactly(1001L);
        assertThat(result.routes().get(0).result().totalHits()).isEqualTo(3L);
        assertThat(result.routes().get(1).failed()).isTrue();
        assertThat(result.routes().get(1).error()).contains("search_phase_execution_exception", "boom");
        assertThat(result.routes().get(1).resultOrEmpty().hits()).isEmpty();
        assertThat(result.routes().get(2).failed()).isFalse();
        assertThat(result.routes().get(2).result().hits()).extracting(h -> h.source().id()).containsExactly(1003L);
        ArgumentCaptor<MsearchRequest> captor = ArgumentCaptor.forClass(MsearchRequest.class);
        verify(client).msearch(captor.capture(), eq(Doc.class));
        assertThat(captor.getValue().searches()).hasSize(3);
    }

    @Test
    void msearchMarksMissingResponseAndThrownFailure() throws Exception {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        SearchService service = new SearchService(client, properties(10, 20, 3000,
                List.of("id", "name", "status")));
        MsearchResponse<Doc> shortResponse = MsearchResponse.of(b -> b.took(9)
                .responses(List.of(resultItem(new Doc(1001L, "库存周转率", 1), 1L))));
        when(client.msearch(any(MsearchRequest.class), eq(Doc.class)))
                .thenReturn(shortResponse)
                .thenThrow(new IOException("down"));
        SearchRequestSpec request = KeywordSearchRequest.builder()
                .index("ai_metric").nativeQuery(SearchFilters.eq("id", 1L)).build();

        MultiSearchResult<Doc> missing = service.multiSearch(List.of(request, request),
                SearchScope.unrestricted(), Doc.class);
        assertThat(missing.tookMillis()).isEqualTo(9L);
        assertThat(missing.routes().get(0).failed()).isFalse();
        assertThat(missing.routes().get(1).failed()).isTrue();
        assertThat(missing.routes().get(1).error()).contains("缺少该路结果");

        MultiSearchResult<Doc> failed = service.multiSearch(List.of(request, request),
                SearchScope.unrestricted(), Doc.class);
        assertThat(failed.routes()).hasSize(2).allSatisfy(route -> {
            assertThat(route.failed()).isTrue();
            assertThat(route.error()).contains("不可用");
        });
    }

    @Test
    void msearchRestoresOrderWhenValidationFailureIsMixedWithValidRoutes() throws Exception {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        SearchService service = new SearchService(client, properties(10, 20, 3000,
                List.of("id", "name", "status")));
        MsearchResponse<Doc> response = MsearchResponse.of(b -> b.took(11).responses(List.of(
                resultItem(new Doc(1001L, "库存周转率", 1), 1L),
                resultItem(new Doc(1003L, "订单履约率", 2), 1L))));
        when(client.msearch(any(MsearchRequest.class), eq(Doc.class))).thenReturn(response);
        SearchRequestSpec first = KeywordSearchRequest.builder()
                .index("ai_metric").nativeQuery(SearchFilters.eq("id", 1L)).build();
        SearchRequestSpec invalid = KeywordSearchRequest.builder()
                .index("ai_metric").query("  ").field("name", 1f).build();
        SearchRequestSpec third = KeywordSearchRequest.builder()
                .index("ai_metric").nativeQuery(SearchFilters.eq("id", 3L)).build();

        MultiSearchResult<Doc> result = service.multiSearch(List.of(first, invalid, third),
                SearchScope.unrestricted(), Doc.class);

        assertThat(result.routes()).extracting(MultiSearchResult.Route::index).containsExactly(0, 1, 2);
        assertThat(result.routes().get(0).failed()).isFalse();
        assertThat(result.routes().get(0).result().hits()).extracting(h -> h.source().id()).containsExactly(1001L);
        assertThat(result.routes().get(1).failed()).isTrue();
        assertThat(result.routes().get(1).error()).contains("请求校验失败");
        assertThat(result.routes().get(2).failed()).isFalse();
        assertThat(result.routes().get(2).result().hits()).extracting(h -> h.source().id()).containsExactly(1003L);
        ArgumentCaptor<MsearchRequest> captor = ArgumentCaptor.forClass(MsearchRequest.class);
        verify(client).msearch(captor.capture(), eq(Doc.class));
        assertThat(captor.getValue().searches()).hasSize(2);
    }

    @Test
    void msearchWithDeniedScopeReturnsOrderedEmptyRoutesWithoutEs() throws Exception {
        ElasticsearchClient client = mock(ElasticsearchClient.class);
        SearchService service = new SearchService(client, properties(10, 20, 3000,
                List.of("id", "name", "status")));
        SearchRequestSpec request = KeywordSearchRequest.builder()
                .index("ai_metric").nativeQuery(SearchFilters.eq("id", 1L)).build();
        MultiSearchResult<Doc> result = service.multiSearch(List.of(request, request),
                SearchScope.denyAll(), Doc.class);
        assertThat(result.routes()).hasSize(2);
        assertThat(result.routes()).extracting(MultiSearchResult.Route::index).containsExactly(0, 1);
        assertThat(result.routes()).allSatisfy(route -> {
            assertThat(route.failed()).isFalse();
            assertThat(route.result().hits()).isEmpty();
        });
        verify(client, never()).msearch(any(MsearchRequest.class), eq(Doc.class));
    }

    private static SearchProperties properties(int defaultTopK, int maxTopK, int socketTimeoutMs,
                                               List<String> fields) {
        return new SearchProperties("http://127.0.0.1:1", null, null,
                100, socketTimeoutMs, defaultTopK, maxTopK, 5,
                List.of("ai_metric"), Map.of("ai_metric", fields));
    }

    private static SearchResponse<Doc> emptyResponse() {
        return SearchResponse.of(b -> b.took(1).timedOut(false)
                .shards(s -> s.total(1).successful(1).failed(0).skipped(0).failures(List.of()))
                .hits(h -> h.total(t -> t.value(0).relation(TotalHitsRelation.Eq)).hits(List.of())));
    }

    private static MultiSearchResponseItem<Doc> resultItem(Doc source, long totalHits) {
        MultiSearchItem<Doc> item = MultiSearchItem.<Doc>of(b -> b.status(200).took(5).timedOut(false)
                .shards(s -> s.total(1).successful(1).failed(0).skipped(0).failures(List.of()))
                .hits(h -> h.total(t -> t.value(totalHits).relation(TotalHitsRelation.Eq))
                        .hits(List.of(Hit.of(x -> x.index("ai_metric").id(String.valueOf(source.id()))
                                .score(1.0).source(source))))));
        return MultiSearchResponseItem.of(b -> b.result(item));
    }
}
