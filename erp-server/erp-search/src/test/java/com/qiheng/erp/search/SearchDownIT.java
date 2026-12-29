package com.qiheng.erp.search;

import com.qiheng.erp.search.config.SearchProperties;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** ES 不可达或超时时与正常零命中区分。 */
class SearchDownIT {

    @Test
    void unreachableEsThrowsUnavailableForSingleAndMarksRoutesForBatch() {
        SearchProperties properties = new SearchProperties("http://127.0.0.1:1", null, null,
                200, 200, 10, 20, 5, List.of("ai_metric"), Map.of("ai_metric", List.of("id", "name")));
        SearchClientFixture fixture = SearchClientFixture.create(properties);
        try {
            SearchService service = fixture.searchService();
            KeywordSearchRequest keyword = KeywordSearchRequest.builder()
                    .index("ai_metric").query("库存").field("name", 1f).topK(5).build();
            assertThatThrownBy(() -> service.keywordSearch(keyword, SearchScope.unrestricted(),
                    java.util.Map.class)).isInstanceOf(SearchUnavailableException.class);
            var result = service.multiSearch(List.of(keyword), SearchScope.unrestricted(), java.util.Map.class);
            assertThat(result.routes().getFirst().failed()).isTrue();
            assertThat(result.routes().getFirst().error()).contains("不可用");
        } finally {
            fixture.close();
        }
    }
}
