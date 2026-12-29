package com.qiheng.erp.search;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.query_dsl.BoolQuery;
import co.elastic.clients.elasticsearch._types.query_dsl.Operator;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch._types.query_dsl.TermsQueryField;
import co.elastic.clients.elasticsearch._types.query_dsl.TextQueryType;
import co.elastic.clients.elasticsearch.core.MsearchRequest;
import co.elastic.clients.elasticsearch.core.MsearchResponse;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.msearch.MultiSearchResponseItem;
import co.elastic.clients.elasticsearch.core.msearch.RequestItem;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.elasticsearch.core.search.HitsMetadata;
import co.elastic.clients.elasticsearch.core.search.ResponseBody;
import com.qiheng.erp.search.config.SearchProperties;
import com.qiheng.erp.search.model.FieldWeight;
import com.qiheng.erp.search.model.MultiSearchResult;
import com.qiheng.erp.search.model.SearchHit;
import com.qiheng.erp.search.model.SearchRequestSpec;
import com.qiheng.erp.search.model.SearchResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * 公共检索入口：关键词、精确、批量 _msearch。
 *
 * <p>所有请求在同一条外层 bool.filter 中附加授权过滤和业务过滤，授权范围不能被业务查询条件
 * 覆盖。索引、字段、topK 和查询文本都在发送前校验，授权拒绝直接返回正常空结果。</p>
 */
public final class SearchService {

    private static final Logger log = LoggerFactory.getLogger(SearchService.class);

    private final ElasticsearchClient client;
    private final SearchProperties properties;

    public SearchService(ElasticsearchClient client, SearchProperties properties) {
        this.client = client;
        this.properties = properties;
    }

    /**
     * BM25 关键词检索。
     *
     * @param request 请求
     * @param scope   服务端授权范围
     * @param type    文档类型
     * @return 统一结果
     */
    public <T> SearchResult<T> keywordSearch(KeywordSearchRequest request, SearchScope scope, Class<T> type) {
        validateScope(scope);
        validateType(type);
        PreparedRoute<T> route = prepare(request, scope, type);
        if (route == null) {
            return SearchResult.empty();
        }
        return execute(route);
    }

    /**
     * 精确值检索。
     *
     * @param request 请求
     * @param scope   服务端授权范围
     * @param type    文档类型
     * @return 统一结果
     */
    public <T> SearchResult<T> exactSearch(ExactSearchRequest request, SearchScope scope, Class<T> type) {
        validateScope(scope);
        validateType(type);
        PreparedRoute<T> route = prepare(request, scope, type);
        if (route == null) {
            return SearchResult.empty();
        }
        return execute(route);
    }

    /**
     * 一次 _msearch 执行多条检索请求，按请求顺序返回，每一路错误单独标记。
     *
     * @param requests 请求列表，至少一条
     * @param scope    服务端授权范围
     * @param type     文档类型
     * @return 批量结果
     */
    public <T> MultiSearchResult<T> multiSearch(List<? extends SearchRequestSpec> requests, SearchScope scope,
                                                Class<T> type) {
        validateScope(scope);
        validateType(type);
        if (requests == null || requests.isEmpty()) {
            throw new IllegalArgumentException("批量检索请求不能为空");
        }
        if (requests.size() > properties.maxMsearchRoutes()) {
            throw new IllegalArgumentException("批量检索请求数量超过上限：" + properties.maxMsearchRoutes());
        }
        List<MultiSearchResult.Route<T>> prebuiltRoutes = new ArrayList<>();
        List<RequestItem> items = new ArrayList<>();
        for (int index = 0; index < requests.size(); index++) {
            SearchRequestSpec request = requests.get(index);
            PreparedRoute<T> route;
            try {
                route = prepare(request, scope, type);
            } catch (RuntimeException error) {
                String reason = "请求校验失败：" + (error.getMessage() == null
                        ? error.getClass().getSimpleName() : error.getMessage());
                prebuiltRoutes.add(new MultiSearchResult.Route<>(index, null, reason));
                continue;
            }
            if (route == null) {
                // 授权拒绝时每一路都返回正常空结果，不调用 ES。
                prebuiltRoutes.add(new MultiSearchResult.Route<>(index, SearchResult.empty(), null));
                continue;
            }
            items.add(toRequestItem(route));
        }
        if (items.isEmpty()) {
            return new MultiSearchResult<>(0L, prebuiltRoutes);
        }
        MsearchRequest msearch = MsearchRequest.of(b -> b.searches(items));
        // 与单条查询保持一致，确保批量结果也返回总数。
        long started = System.nanoTime();
        try {
            MsearchResponse<T> response = client.msearch(msearch, type);
            return mapMultiResponse(response, requests.size(), prebuiltRoutes);
        } catch (IOException | ElasticsearchException error) {
            log.warn("批量检索失败 routes={} errorType={}", requests.size(), error.getClass().getSimpleName());
            String reason = "Elasticsearch 批量检索不可用：" + error.getClass().getSimpleName();
            List<MultiSearchResult.Route<T>> failed = new ArrayList<>(requests.size());
            for (int index = 0; index < requests.size(); index++) {
                failed.add(new MultiSearchResult.Route<>(index, null, reason));
            }
            return new MultiSearchResult<>(elapsedMillis(started), failed);
        }
    }

    private <T> MultiSearchResult<T> mapMultiResponse(MsearchResponse<T> response, int requestCount,
                                                      List<MultiSearchResult.Route<T>> prebuiltRoutes) {
        List<MultiSearchResult.Route<T>> routes = new ArrayList<>(requestCount);
        List<MultiSearchResponseItem<T>> responses = response.responses();
        Map<Integer, MultiSearchResult.Route<T>> prebuiltByIndex = new HashMap<>();
        for (MultiSearchResult.Route<T> route : prebuiltRoutes) {
            prebuiltByIndex.put(route.index(), route);
        }
        int cursor = 0;
        // 预构造的拒绝/校验失败路不进入 msearch，这里按原始请求顺序还原：占位，其余按响应顺序消费。
        for (int index = 0; index < requestCount; index++) {
            MultiSearchResult.Route<T> prebuilt = prebuiltByIndex.get(index);
            if (prebuilt != null) {
                routes.add(prebuilt);
                continue;
            }
            if (cursor >= responses.size()) {
                routes.add(new MultiSearchResult.Route<>(index, null, "批量检索响应缺少该路结果"));
                continue;
            }
            MultiSearchResponseItem<T> item = responses.get(cursor++);
            if (item.isFailure()) {
                String reason = item.failure().error() == null
                        ? "子查询失败：" + item.failure().status()
                        : item.failure().error().type() + ": " + item.failure().error().reason();
                routes.add(new MultiSearchResult.Route<>(index, null, reason));
            } else {
                routes.add(new MultiSearchResult.Route<>(index, toResult(item.result()), null));
            }
        }
        return new MultiSearchResult<>(response.took(), routes);
    }

    private <T> SearchResult<T> execute(PreparedRoute<T> route) {
        try {
            SearchResponse<T> response = client.search(route.request(), route.type());
            return toResult(response);
        } catch (IOException | ElasticsearchException error) {
            log.warn("检索失败 index={} errorType={}", route.index(), error.getClass().getSimpleName());
            throw new SearchUnavailableException("Elasticsearch 检索不可用：" + error.getClass().getSimpleName(), error);
        }
    }

    private <T> PreparedRoute<T> prepare(SearchRequestSpec spec, SearchScope scope, Class<T> type) {
        if (spec == null) {
            throw new IllegalArgumentException("检索请求不能为空");
        }
        String index = SearchIndexNames.require(spec.index());
        if (!properties.isAllowedIndex(index)) {
            throw new IllegalArgumentException("索引未在允许清单中：" + index);
        }
        if (scope.isDenied()) {
            return null;
        }
        int topK = resolveTopK(spec.topK());
        List<String> sourceFields = validateFields(index, spec.sourceFields(), "sourceFields");
        Query businessQuery;
        if (spec instanceof KeywordSearchRequest keyword) {
            businessQuery = keywordQuery(index, keyword);
        } else if (spec instanceof ExactSearchRequest exact) {
            businessQuery = exactQuery(index, exact);
        } else {
            throw new IllegalArgumentException("不支持的检索请求类型：" + spec.getClass().getName());
        }
        SearchRequest request = buildSearchRequest(index, topK, businessQuery, spec.filters(), scope,
                sourceFields, resolveTimeout(spec.timeoutMillis()));
        return new PreparedRoute<>(type, index, request);
    }

    private <T> RequestItem toRequestItem(PreparedRoute<T> route) {
        return RequestItem.of(item -> {
            item.header(header -> header.index(route.index()));
            item.body(body -> {
                body.query(route.request().query()).size(route.request().size()).timeout(route.request().timeout());
                if (route.request().source() != null) {
                    body.source(route.request().source());
                }
                body.trackTotalHits(t -> t.enabled(true));
                return body;
            });
            return item;
        });
    }

    private Query keywordQuery(String index, KeywordSearchRequest request) {
        if (request.nativeQuery() != null) {
            if (request.query() != null && !request.query().isBlank()) {
                throw new IllegalArgumentException("query 与 nativeQuery 只允许提供一个");
            }
            if (!request.fields().isEmpty()) {
                throw new IllegalArgumentException("fields 与 nativeQuery 只允许提供一个");
            }
            return request.nativeQuery();
        }
        if (request.fields().isEmpty()) {
            throw new IllegalArgumentException("关键词检索至少需要一个字段和权重");
        }
        List<String> fieldNames = new ArrayList<>(request.fields().size());
        List<String> fieldSpecs = new ArrayList<>(request.fields().size());
        for (FieldWeight field : request.fields()) {
            if (field == null || field.field() == null || field.field().isBlank()) {
                throw new IllegalArgumentException("检索字段不能为空");
            }
            if (!Float.isFinite(field.weight()) || field.weight() <= 0) {
                throw new IllegalArgumentException("字段权重必须是正数：" + field.field());
            }
            String name = field.field().trim();
            fieldNames.add(name);
            fieldSpecs.add(name + "^" + formatWeight(field.weight()));
        }
        validateFields(index, fieldNames, "fields");
        if (request.query() == null || request.query().isBlank()) {
            throw new IllegalArgumentException("关键词检索查询文本不能为空");
        }
        Operator operator = request.operator() == null ? Operator.Or : request.operator();
        String minimum = request.minimumShouldMatch() == null || request.minimumShouldMatch().isBlank()
                ? null : request.minimumShouldMatch().trim();
        return Query.of(q -> q.multiMatch(m -> {
            m.query(request.query().trim()).fields(fieldSpecs).operator(operator).type(TextQueryType.BestFields);
            if (minimum != null) {
                m.minimumShouldMatch(minimum);
            }
            return m;
        }));
    }

    private Query exactQuery(String index, ExactSearchRequest request) {
        if (request.nativeQuery() != null) {
            if (!request.fields().isEmpty() || !request.values().isEmpty()) {
                throw new IllegalArgumentException("nativeQuery 与 fields/values 只允许提供一种");
            }
            return request.nativeQuery();
        }
        if (request.fields().isEmpty()) {
            throw new IllegalArgumentException("精确检索至少需要一个字段");
        }
        List<String> fields = validateFields(index, request.fields(), "fields");
        if (request.values().isEmpty()) {
            throw new IllegalArgumentException("精确检索匹配值不能为空");
        }
        List<FieldValue> values = new ArrayList<>(request.values().size());
        for (Object value : request.values()) {
            values.add(exactValue(value));
        }
        List<Query> should = new ArrayList<>(fields.size());
        for (String field : fields) {
            should.add(Query.of(q -> q.terms(t -> t.field(field)
                    .terms(TermsQueryField.of(f -> f.value(values))))));
        }
        return Query.of(q -> q.bool(BoolQuery.of(b -> b.should(should).minimumShouldMatch("1"))));
    }

    private SearchRequest buildSearchRequest(String index, int topK, Query businessQuery, List<Query> filters,
                                             SearchScope scope, List<String> sourceFields, String timeout) {
        Query query = Query.of(q -> q.bool(b -> {
            b.must(businessQuery);
            if (filters != null) {
                for (Query filter : filters) {
                    if (filter == null) {
                        throw new IllegalArgumentException("业务过滤条件不能为空");
                    }
                    b.filter(filter);
                }
            }
            // 授权过滤永远位于最外层 bool.filter，业务查询无法覆盖。
            scope.permissionFilter().ifPresent(b::filter);
            return b;
        }));
        return SearchRequest.of(s -> {
            s.index(index).query(query).size(topK).timeout(timeout).trackTotalHits(t -> t.enabled(true));
            if (!sourceFields.isEmpty()) {
                s.source(src -> src.filter(f -> f.includes(sourceFields)));
            }
            return s;
        });
    }

    private List<String> validateFields(String index, List<String> fields, String role) {
        if (fields == null) {
            return List.of();
        }
        List<String> known = properties.fieldsOf(index);
        if (fields.isEmpty()) {
            return List.of();
        }
        if (known.isEmpty()) {
            throw new IllegalArgumentException("索引未配置允许字段：" + index);
        }
        List<String> normalized = new ArrayList<>(fields.size());
        for (String field : fields) {
            if (field == null || field.isBlank()) {
                throw new IllegalArgumentException(role + " 中字段名不能为空");
            }
            String value = field.trim();
            if (!known.contains(value)) {
                throw new IllegalArgumentException("字段未在索引配置中声明：" + index + "." + value);
            }
            normalized.add(value);
        }
        return List.copyOf(normalized);
    }

    private int resolveTopK(int requested) {
        int topK = requested <= 0 ? properties.defaultTopK() : requested;
        if (topK < 1 || topK > properties.maxTopK()) {
            throw new IllegalArgumentException("topK 超出允许范围：1-" + properties.maxTopK());
        }
        return topK;
    }

    private String resolveTimeout(Long timeoutMillis) {
        long value = timeoutMillis == null ? properties.socketTimeoutMs() : timeoutMillis;
        if (value < 1 || value > 600_000) {
            throw new IllegalArgumentException("查询超时必须在 1-600000 毫秒之间");
        }
        return value + "ms";
    }

    private <T> SearchResult<T> toResult(ResponseBody<T> body) {
        HitsMetadata<T> metadata = body.hits();
        Long total = metadata == null ? 0L : metadata.total() == null ? null : metadata.total().value();
        String relation = metadata == null || metadata.total() == null
                ? null : metadata.total().relation() == null ? null : metadata.total().relation().jsonValue();
        List<Hit<T>> raw = metadata == null || metadata.hits() == null ? List.of() : metadata.hits();
        List<SearchHit<T>> hits = new ArrayList<>(raw.size());
        int rank = 1;
        for (Hit<T> hit : raw) {
            hits.add(new SearchHit<>(hit.id(), hit.score(), rank++, hit.source()));
        }
        return new SearchResult<>(body.took(), total, relation, hits);
    }

    private static void validateScope(SearchScope scope) {
        if (scope == null) {
            throw new IllegalArgumentException("授权范围不能为空");
        }
    }

    private static void validateType(Class<?> type) {
        if (type == null) {
            throw new IllegalArgumentException("返回类型不能为空");
        }
    }

    private static String formatWeight(float weight) {
        if (weight == Math.rint(weight)) {
            return String.valueOf((long) weight);
        }
        return Float.toString(weight);
    }

    private static FieldValue exactValue(Object value) {
        if (value == null) {
            throw new IllegalArgumentException("精确检索匹配值不能为空");
        }
        if (value instanceof String text) {
            return FieldValue.of(text);
        }
        if (value instanceof Boolean bool) {
            return FieldValue.of(bool);
        }
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long) {
            return FieldValue.of(((Number) value).longValue());
        }
        if (value instanceof Number number) {
            return FieldValue.of(number.doubleValue());
        }
        throw new IllegalArgumentException("不支持的精确匹配值类型：" + value.getClass().getName());
    }

    private static long elapsedMillis(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }

    private record PreparedRoute<T>(Class<T> type, String index, SearchRequest request) {
    }
}
