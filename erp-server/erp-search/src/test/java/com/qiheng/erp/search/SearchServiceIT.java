package com.qiheng.erp.search;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.search.config.SearchProperties;
import com.qiheng.erp.search.model.MultiSearchResult;
import com.qiheng.erp.search.model.SearchResult;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 真实 ES 9.5.9 + IK 验证，每个用例使用隔离索引并在结束时删除。 */
@EnabledIfEnvironmentVariable(named = "ERP_SEARCH_IT", matches = "true")
class SearchServiceIT {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private final ObjectMapper mapper = new ObjectMapper();
    private SearchClientFixture fixture;
    private SearchService search;
    private SearchIndexService indices;
    private SearchDocumentService documents;
    private String index;

    public record MetricDoc(long id, String name, List<String> aliases, List<String> keywords,
                            String description, String moduleCode, int status, int version) {
    }

    @BeforeEach
    void setUp() {
        String password = System.getenv("ERP_SEARCH_ES_PASSWORD");
        assertThat(password).as("ERP_SEARCH_ES_PASSWORD").isNotBlank();
        String url = System.getenv().getOrDefault("ERP_SEARCH_ES_URL", "http://127.0.0.1:9200");
        index = "erp_search_it_" + System.currentTimeMillis() + "_" + SEQ.incrementAndGet();
        SearchProperties properties = new SearchProperties(url, "elastic", password,
                3000, 5000, 10, 50, 20, List.of(index), Map.of(index, List.of(
                "id", "name", "name.keyword", "aliases", "aliases.keyword", "keywords",
                "description", "moduleCode", "status", "version")));
        fixture = SearchClientFixture.create(properties);
        search = fixture.searchService();
        indices = fixture.indexService();
        documents = fixture.documentService();
        indices.createIndex(index, """
                {
                  "settings": {"number_of_shards": 1, "number_of_replicas": 0},
                  "mappings": {
                    "properties": {
                      "id": {"type": "long"},
                      "name": {"type": "text", "analyzer": "ik_max_word", "search_analyzer": "ik_smart",
                               "fields": {"keyword": {"type": "keyword"}}},
                      "aliases": {"type": "text", "analyzer": "ik_max_word", "search_analyzer": "ik_smart",
                                  "fields": {"keyword": {"type": "keyword"}}},
                      "keywords": {"type": "text", "analyzer": "ik_max_word", "search_analyzer": "ik_smart"},
                      "description": {"type": "text", "analyzer": "ik_max_word", "search_analyzer": "ik_smart"},
                      "moduleCode": {"type": "keyword"},
                      "status": {"type": "integer"},
                      "version": {"type": "integer"}
                    }
                  }
                }
                """);
    }

    @AfterEach
    void tearDown() {
        if (fixture != null) {
            try {
                if (index != null) {
                    indices.deleteIndex(index);
                }
            } finally {
                fixture.close();
            }
        }
    }

    @Test
    void indexMappingAndDocumentCrudWithVersionGuard() throws Exception {
        assertThat(indices.indexExists(index)).isTrue();
        JsonNode mapping = indices.getMapping(index);
        assertThat(mapping.toString()).contains("ik_max_word").contains("moduleCode");

        MetricDoc v1 = doc(1001, "库存周转率", List.of("存货周转率"), List.of("库存消耗速度", "商品动销"),
                "衡量指定期间内商品库存的周转效率。", "warehouse", 1, 1);
        documents.indexDocument(index, "1001", v1, 1L);
        documents.indexDocument(index, "1001", v1, 1L);
        documents.refresh(index);
        assertThat(indices.count(index)).isEqualTo(1L);
        assertThat(documents.getDocument(index, "1001", MetricDoc.class).name()).isEqualTo("库存周转率");

        MetricDoc v2 = doc(1001, "库存周转率", List.of("存货周转率"), List.of("库存消耗速度", "商品动销"),
                "衡量指定期间内商品库存的周转效率（更新）。", "warehouse", 1, 2);
        documents.indexDocument(index, "1001", v2, 2L);
        // 旧版本不能覆盖新版本
        assertThatThrownBy(() -> documents.indexDocument(index, "1001", v1, 1L))
                .isInstanceOf(SearchException.class);

        documents.indexDocument(index, "1002", doc(1002, "库存金额", List.of("库存资金占用"),
                List.of("资金占用", "库存价值"), "库存资金占用金额。", "warehouse", 1, 1), 1L);
        documents.indexDocument(index, "1003", doc(1003, "订单履约率", List.of("按期交付率"),
                List.of("交付达成", "按期出库"), "按期出库订单数除以已出库订单数。", "sales", 1, 1), 1L);
        documents.indexDocument(index, "1004", doc(1004, "停用指标", List.of(), List.of("停用"),
                "停用记录。", "warehouse", 0, 1), 1L);
        documents.refresh(index);
        assertThat(indices.count(index)).isEqualTo(4L);

        assertThat(documents.deleteDocument(index, "1004")).isTrue();
        assertThat(documents.deleteDocument(index, "1004")).isFalse();
        documents.refresh(index);
        assertThat(documents.getDocument(index, "1004", MetricDoc.class)).isNull();
    }

    @Test
    void ikKeywordExactBatchAndPermissionScope() throws Exception {
        seedMetrics();
        SearchResult<MetricDoc> raw = search.keywordSearch(KeywordSearchRequest.builder()
                .index(index).query("哪些商品库存积压，库存周转怎么样")
                .field("name", 5f).field("aliases", 4f).field("keywords", 3f).field("description", 1f)
                .filter(SearchFilters.eq("status", 1))
                .sourceFields(List.of("id", "name", "description", "keywords", "version"))
                .topK(10).build(), SearchScope.unrestricted(), MetricDoc.class);
        assertThat(raw.hits()).isNotEmpty();
        assertThat(raw.hits().getFirst().source().name()).isEqualTo("库存周转率");
        assertThat(raw.hits().getFirst().rank()).isEqualTo(1);
        assertThat(raw.totalHits()).isEqualTo(2L);

        SearchResult<MetricDoc> exact = search.exactSearch(ExactSearchRequest.builder()
                .index(index).fields("name.keyword", "aliases.keyword")
                .values(List.of("存货周转率", "不存在的指标"))
                .filter(SearchFilters.eq("status", 1))
                .sourceFields(List.of("id", "name", "description", "keywords", "version"))
                .topK(10).build(), SearchScope.unrestricted(), MetricDoc.class);
        assertThat(exact.hits()).extracting(hit -> hit.source().id()).containsExactly(1001L);

        KeywordSearchRequest expanded = KeywordSearchRequest.builder()
                .index(index).query("商品动销 库存积压")
                .field("name", 5f).field("keywords", 3f).field("description", 1f)
                .filter(SearchFilters.eq("status", 1))
                .sourceFields(List.of("id", "name", "version")).topK(10).build();
        MultiSearchResult<MetricDoc> batch = search.multiSearch(
                List.of(ExactSearchRequest.builder().index(index).fields("name.keyword")
                                .values(List.of("库存周转率")).filter(SearchFilters.eq("status", 1))
                                .sourceFields(List.of("id", "name")).topK(10).build(), expanded),
                SearchScope.unrestricted(), MetricDoc.class);
        assertThat(batch.routes()).hasSize(2);
        assertThat(batch.routes().getFirst().failed()).isFalse();
        assertThat(batch.routes().getFirst().result().hits()).extracting(h -> h.source().id()).containsExactly(1001L);
        assertThat(batch.routes().get(1).result().hits()).extracting(h -> h.source().id()).contains(1001L);

        SearchScope warehouseOnly = SearchScope.forModules("moduleCode", List.of("warehouse"), false);
        SearchResult<MetricDoc> scoped = search.keywordSearch(KeywordSearchRequest.builder()
                .index(index).query("库存")
                .field("name", 5f).field("keywords", 3f).field("description", 1f)
                .filter(SearchFilters.eq("status", 1))
                .sourceFields(List.of("id", "moduleCode")).topK(10).build(), warehouseOnly, MetricDoc.class);
        assertThat(scoped.hits()).isNotEmpty();
        assertThat(scoped.hits()).allMatch(hit -> "warehouse".equals(hit.source().moduleCode()));

        // 业务过滤不能绕过授权范围
        SearchResult<MetricDoc> bypassAttempt = search.keywordSearch(KeywordSearchRequest.builder()
                .index(index).query("订单履约率")
                .field("name", 10f).field("description", 1f)
                .filter(SearchFilters.eq("moduleCode", "sales"))
                .sourceFields(List.of("id", "moduleCode")).topK(10).build(), warehouseOnly, MetricDoc.class);
        assertThat(bypassAttempt.hits()).isEmpty();

        // 空模块授权必须返回零结果
        SearchScope denied = SearchScope.forModules("moduleCode", List.of(), false);
        assertThat(search.keywordSearch(KeywordSearchRequest.builder().index(index).query("库存")
                .field("name", 5f).topK(10).build(), denied, MetricDoc.class).hits()).isEmpty();
    }

    private void seedMetrics() {
        var docs = List.of(
                new SearchDocumentService.IndexedDocument("1001",
                        doc(1001, "库存周转率", List.of("存货周转率", "库存周转次数"),
                                List.of("库存消耗速度", "库存流动性", "商品动销", "库存积压"),
                                "衡量指定期间内商品库存的周转效率。", "warehouse", 1, 1), 1L),
                new SearchDocumentService.IndexedDocument("1002",
                        doc(1002, "库存金额", List.of("库存资金占用", "库存价值"),
                                List.of("资金占用", "库存价值", "库存积压"),
                                "库存资金占用金额。", "warehouse", 1, 1), 1L),
                new SearchDocumentService.IndexedDocument("1003",
                        doc(1003, "订单履约率", List.of("按期交付率"),
                                List.of("交付达成", "按期出库"),
                                "按期出库订单数除以已出库订单数。", "sales", 1, 1), 1L),
                new SearchDocumentService.IndexedDocument("1004",
                        doc(1004, "停用指标", List.of(), List.of("停用"),
                                "停用记录。", "warehouse", 0, 1), 1L),
                new SearchDocumentService.IndexedDocument("1005",
                        doc(1005, "已删除指标", List.of(), List.of("删除"),
                                "已删除记录。", "warehouse", 1, 1), 1L));
        var result = documents.bulkIndex(index, docs, true);
        assertThat(result.failures()).isEmpty();
        var delete = documents.bulkDelete(index, List.of("1004", "1005"), true);
        assertThat(delete.failures()).isEmpty();
        documents.refresh(index);
    }

    private static MetricDoc doc(long id, String name, List<String> aliases, List<String> keywords,
                                 String description, String moduleCode, int status, int version) {
        return new MetricDoc(id, name, aliases, keywords, description, moduleCode, status, version);
    }
}
