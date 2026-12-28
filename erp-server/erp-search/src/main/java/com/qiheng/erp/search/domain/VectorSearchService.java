package com.qiheng.erp.search.domain;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.KnnSearch;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.elasticsearch.core.search.HitsMetadata;
import com.qiheng.erp.search.SearchScope;
import com.qiheng.erp.search.SearchUnavailableException;
import com.qiheng.erp.search.config.SearchProperties;
import com.qiheng.erp.search.model.SearchHit;
import com.qiheng.erp.search.model.SearchResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 公共向量 kNN 检索入口，复用既有 ElasticsearchClient、SearchScope 和 SearchProperties 校验。
 *
 * <p>kNN 过滤条件同时附加授权范围和业务过滤；返回字段默认排除 embedding，避免常规召回返回向量。</p>
 */
public final class VectorSearchService {

    private static final Logger log = LoggerFactory.getLogger(VectorSearchService.class);
    private static final String EMBEDDING_FIELD = "embedding";

    private final ElasticsearchClient client;
    private final SearchProperties properties;

    public VectorSearchService(ElasticsearchClient client, SearchProperties properties) {
        this.client = client;
        this.properties = properties;
    }

    /**
     * 执行向量 kNN 检索。
     *
     * @param request 向量检索请求
     * @param scope   服务端授权范围
     * @param type    返回文档类型
     * @return 按 ES 相关度排序的结果；授权拒绝返回正常空结果
     */
    public <T> SearchResult<T> vectorSearch(VectorSearchRequest request, SearchScope scope, Class<T> type) {
        if (scope == null) {
            throw new IllegalArgumentException("授权范围不能为空");
        }
        if (type == null) {
            throw new IllegalArgumentException("返回类型不能为空");
        }
        if (request == null) {
            throw new IllegalArgumentException("向量检索请求不能为空");
        }
        String index = requireIndex(request.index());
        if (!properties.isAllowedIndex(index)) {
            throw new IllegalArgumentException("索引未在允许清单中：" + index);
        }
        if (scope.isDenied()) {
            return SearchResult.empty();
        }
        int topK = resolveTopK(request.topK());
        int numCandidates = request.numCandidates() > 0 ? request.numCandidates() : 100;
        if (numCandidates < topK) {
            throw new IllegalArgumentException("numCandidates 不能小于 topK");
        }
        List<Float> vector = validateVector(request.queryVector());
        List<String> sourceFields = resolveSourceFields(index, request.sourceFields());
        List<Query> filters = new ArrayList<>();
        for (Query filter : request.filters()) {
            if (filter == null) {
                throw new IllegalArgumentException("业务过滤条件不能为空");
            }
            filters.add(filter);
        }
        scope.permissionFilter().ifPresent(filters::add);
        String timeout = resolveTimeout(request.timeoutMillis());
        KnnSearch knn = KnnSearch.of(k -> {
            k.field(EMBEDDING_FIELD).queryVector(vector).k(topK).numCandidates(numCandidates);
            if (!filters.isEmpty()) {
                k.filter(filters);
            }
            return k;
        });
        SearchRequest searchRequest = SearchRequest.of(s -> {
            s.index(index).size(topK).timeout(timeout).knn(knn).trackTotalHits(t -> t.enabled(true));
            if (!sourceFields.isEmpty()) {
                s.source(src -> src.filter(f -> f.includes(sourceFields)));
            }
            return s;
        });
        try {
            SearchResponse<T> response = client.search(searchRequest, type);
            return toResult(response);
        } catch (IOException | ElasticsearchException error) {
            log.warn("向量检索失败 index={} errorType={}", index, error.getClass().getSimpleName());
            throw new SearchUnavailableException("Elasticsearch 向量检索不可用：" + error.getClass().getSimpleName(),
                    error);
        }
    }

    private List<Float> validateVector(List<Float> vector) {
        if (vector == null || vector.isEmpty()) {
            throw new IllegalArgumentException("查询向量不能为空");
        }
        List<Float> values = new ArrayList<>(vector.size());
        boolean nonZero = false;
        for (Float value : vector) {
            if (value == null || !Float.isFinite(value)) {
                throw new IllegalArgumentException("查询向量必须为有限数值");
            }
            if (value != 0.0f) {
                nonZero = true;
            }
            values.add(value);
        }
        if (!nonZero) {
            throw new IllegalArgumentException("查询向量不能全为零");
        }
        return List.copyOf(values);
    }

    private List<String> resolveSourceFields(String index, List<String> requested) {
        List<String> known = properties.fieldsOf(index);
        if (known.isEmpty()) {
            throw new IllegalArgumentException("索引未配置允许字段：" + index);
        }
        if (requested == null || requested.isEmpty()) {
            return known.stream().filter(field -> !EMBEDDING_FIELD.equals(field)).toList();
        }
        List<String> fields = new ArrayList<>();
        for (String field : requested) {
            if (field == null || field.isBlank()) {
                throw new IllegalArgumentException("sourceFields 中字段名不能为空");
            }
            String value = field.trim();
            if (EMBEDDING_FIELD.equals(value)) {
                // 常规召回不返回向量数组。
                continue;
            }
            if (!known.contains(value)) {
                throw new IllegalArgumentException("字段未在索引配置中声明：" + index + "." + value);
            }
            if (!fields.contains(value)) {
                fields.add(value);
            }
        }
        return List.copyOf(fields);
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
            throw new IllegalArgumentException("查询超时必须为 1-600000 毫秒之间");
        }
        return value + "ms";
    }

    private static String requireIndex(String index) {
        if (index == null || index.isBlank()) {
            throw new IllegalArgumentException("索引名不能为空");
        }
        String value = index.trim();
        if (value.length() > 255 || value.contains(" ") || value.contains("/")) {
            throw new IllegalArgumentException("索引名不合法：" + index);
        }
        return value;
    }

    private <T> SearchResult<T> toResult(SearchResponse<T> response) {
        HitsMetadata<T> metadata = response.hits();
        Long total = metadata == null ? 0L : metadata.total() == null ? null : metadata.total().value();
        String relation = metadata == null || metadata.total() == null || metadata.total().relation() == null
                ? null : metadata.total().relation().jsonValue();
        List<Hit<T>> raw = metadata == null || metadata.hits() == null ? List.of() : metadata.hits();
        List<SearchHit<T>> hits = new ArrayList<>(raw.size());
        int rank = 1;
        for (Hit<T> hit : raw) {
            hits.add(new SearchHit<>(hit.id(), hit.score(), rank++, hit.source()));
        }
        return new SearchResult<>(response.took(), total, relation, hits);
    }
}
