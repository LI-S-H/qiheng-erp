package com.qiheng.erp.search;

import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import com.qiheng.erp.search.config.SearchProperties;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class SearchFiltersTest {

    @Test
    void filtersBuildOfficialQueriesAndEmptyInMatchesNothing() {
        Query eq = SearchFilters.eq("status", 1);
        Query in = SearchFilters.in("moduleCode", List.of("warehouse", "sales"));
        Query empty = SearchFilters.in("moduleCode", List.of());
        Query range = SearchFilters.gte("version", 2);
        assertThat(eq.isTerm()).isTrue();
        assertThat(in.isTerms()).isTrue();
        assertThat(empty.isMatchNone()).isTrue();
        assertThat(range.isRange()).isTrue();
        assertThat(SearchFilters.matchNone().isMatchNone()).isTrue();
    }

    @Test
    void emptyModuleScopeDeniesInsteadOfQueryingAll() {
        assertThat(SearchScope.forModules("moduleCode", List.of(), false).isDenied()).isTrue();
        assertThat(SearchScope.forModules("moduleCode", List.of("warehouse"), false).isDenied()).isFalse();
        assertThat(SearchScope.forModules("moduleCode", List.of(), true).isUnrestricted()).isTrue();
        assertThatThrownBy(() -> SearchScope.of(null)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void requestsUseLombokBuilderWithFieldShorthand() {
        KeywordSearchRequest keyword = KeywordSearchRequest.builder()
                .index("ai_metric").query("库存周转")
                .field("name", 5f).field("description", 1f)
                .filter(SearchFilters.eq("status", 1))
                .sourceFields(List.of("id", "name")).topK(10).build();
        ExactSearchRequest exact = ExactSearchRequest.builder()
                .index("ai_metric").fields("name.keyword", "aliases.keyword")
                .values(List.of("库存周转率")).filter(SearchFilters.eq("status", 1))
                .sourceFields(List.of("id", "name")).topK(10).build();
        assertThat(keyword.fields()).extracting("field").containsExactly("name", "description");
        assertThat(keyword.filters()).hasSize(1);
        assertThat(exact.fields()).containsExactly("name.keyword", "aliases.keyword");
        assertThat(exact.values()).containsExactly("库存周转率");
    }

    @Test
    void validationRejectsInvalidIndexQueryAndWeightsBeforeCallingEs() {
        SearchProperties properties = new SearchProperties("http://127.0.0.1:1", null, null,
                100, 100, 10, 20, 5, List.of("ai_metric"), java.util.Map.of(
                "ai_metric", List.of("id", "name", "name.keyword", "description", "status")));
        SearchService service = new SearchService(null, properties);
        SearchScope scope = SearchScope.unrestricted();
        assertThatThrownBy(() -> service.keywordSearch(KeywordSearchRequest.builder()
                .index("other").query("库存").field("name", 1f).build(), scope, Object.class))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("索引未在允许清单");
        assertThatThrownBy(() -> service.keywordSearch(KeywordSearchRequest.builder()
                .index("ai_metric").query("  ").field("name", 1f).build(), scope, Object.class))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> service.keywordSearch(KeywordSearchRequest.builder()
                .index("ai_metric").query("库存").field("name", 0f).build(), scope, Object.class))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("权重");
        assertThatThrownBy(() -> service.keywordSearch(KeywordSearchRequest.builder()
                .index("ai_metric").query("库存").field("unknown", 1f).build(), scope, Object.class))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("字段未在索引配置");
        assertThatThrownBy(() -> service.keywordSearch(KeywordSearchRequest.builder()
                .index("ai_metric").query("库存").field("name", 1f).topK(21).build(), scope, Object.class))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("topK");
        assertThatThrownBy(() -> service.keywordSearch(KeywordSearchRequest.builder()
                .index("ai_metric").query("库存").field("name", 1f).build(), null, Object.class))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("授权范围");
    }

    @Test
    void deniedScopeReturnsEmptyWithoutTouchingEs() {
        SearchProperties properties = new SearchProperties("http://127.0.0.1:1", null, null,
                100, 100, 10, 20, 5, List.of("ai_metric"), java.util.Map.of(
                "ai_metric", List.of("id", "name", "status")));
        SearchService service = new SearchService(null, properties);
        var keyword = KeywordSearchRequest.builder()
                .index("ai_metric").query("库存").field("name", 1f).build();
        var exact = ExactSearchRequest.builder()
                .index("ai_metric").fields("name.keyword").values(List.of("库存")).build();
        assertThat(service.keywordSearch(keyword, SearchScope.denyAll(), Object.class).hits()).isEmpty();
        var result = service.multiSearch(List.of(keyword, exact), SearchScope.denyAll(), Object.class);
        assertThat(result.routes()).hasSize(2);
        assertThat(result.routes()).allSatisfy(route -> {
            assertThat(route.failed()).isFalse();
            assertThat(route.result().hits()).isEmpty();
        });
    }
}
