package com.qiheng.erp.search.domain;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.ElasticsearchException;
import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch.core.SearchRequest;
import co.elastic.clients.elasticsearch.core.SearchResponse;
import co.elastic.clients.elasticsearch.core.search.Hit;
import co.elastic.clients.elasticsearch.core.search.HitsMetadata;
import com.qiheng.erp.search.SearchFilters;
import com.qiheng.erp.search.SearchScope;
import com.qiheng.erp.search.SearchUnavailableException;
import com.qiheng.erp.search.config.SearchProperties;
import com.qiheng.erp.search.model.SearchHit;
import com.qiheng.erp.search.model.SearchResult;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 按精确 term 读取某一文档/分组在索引中的全部条目，供同步对账和残留检查使用。 */
public final class SearchTermQueryService {

    private final ElasticsearchClient client;
    private final SearchProperties properties;

    public SearchTermQueryService(ElasticsearchClient client, SearchProperties properties) {
        this.client = client;
        this.properties = properties;
    }

    /**
     * 查询指定字段等于给定值的所有文档。
     *
     * @param index        索引或别名
     * @param field        精确匹配字段（必须为配置允许字段）
     * @param value        匹配值
     * @param sourceFields 返回字段，空则返回除向量外全部配置字段
     * @param limit        最大返回条数
     * @param scope        服务端授权范围
     * @param type         返回类型
     * @return 查询结果
     */
    public <T> SearchResult<T> searchByTerm(String index, String field, Object value, List<String> sourceFields,
                                            int limit, SearchScope scope, Class<T> type) {
        String target = requireIndex(index);
        if (!properties.isAllowedIndex(target)) {
            throw new IllegalArgumentException("索引未在允许清单中：" + target);
        }
        if (scope == null || type == null) {
            throw new IllegalArgumentException("授权范围和返回类型不能为空");
        }
        if (scope.isDenied()) {
            return SearchResult.empty();
        }
        if (field == null || field.isBlank() || value == null) {
            throw new IllegalArgumentException("精确查询字段和值不能为空");
        }
        List<String> known = properties.fieldsOf(target);
        if (!known.contains(field)) {
            throw new IllegalArgumentException("字段未在索引配置中声明：" + target + "." + field);
        }
        if (limit < 1 || limit > 10_000) {
            throw new IllegalArgumentException("limit 超出允许范围：1-10000");
        }
        List<String> fields = sourceFields == null || sourceFields.isEmpty()
                ? known.stream().filter(name -> !"embedding".equals(name)).toList()
                : sourceFields.stream().filter(name -> !"embedding".equals(name)).toList();
        for (String name : fields) {
            if (!known.contains(name)) {
                throw new IllegalArgumentException("字段未在索引配置中声明：" + target + "." + name);
            }
        }
        List<Query> filters = new ArrayList<>();
        filters.add(Query.of(q -> q.term(t -> t.field(field).value(fieldValue(value)))));
        scope.permissionFilter().ifPresent(filters::add);
        Query query = Query.of(q -> q.bool(b -> b.filter(filters)));
        SearchRequest request = SearchRequest.of(s -> {
            s.index(target).query(query).size(limit).trackTotalHits(t -> t.enabled(true));
            if (!fields.isEmpty()) {
                s.source(src -> src.filter(f -> f.includes(fields)));
            }
            return s;
        });
        try {
            SearchResponse<T> response = client.search(request, type);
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
        } catch (IOException | ElasticsearchException error) {
            throw new SearchUnavailableException("Elasticsearch 查询不可用：" + error.getClass().getSimpleName(),
                    error);
        }
    }

    /** 列出索引内全部文档 ID（只取 _id），用于发现错误 documentId 的孤儿残留块。 */
    public List<String> listAllIds(String index, SearchScope scope) {
        String target = requireIndex(index);
        if (!properties.isAllowedIndex(target)) {
            throw new IllegalArgumentException("索引未在允许清单中：" + target);
        }
        if (scope == null || scope.isDenied()) {
            return List.of();
        }
        SearchRequest request = SearchRequest.of(s -> {
            s.index(target).query(SearchFilters.matchAll()).size(10_000).source(src -> src.fetch(false));
            scope.permissionFilter().ifPresent(filter -> s.query(Query.of(q -> q.bool(b -> b
                    .must(SearchFilters.matchAll()).filter(filter)))));
            return s;
        });
        try {
            SearchResponse<Map> response = client.search(request, Map.class);
            HitsMetadata<Map> metadata = response.hits();
            List<Hit<Map>> raw = metadata == null || metadata.hits() == null ? List.of() : metadata.hits();
            List<String> ids = new ArrayList<>(raw.size());
            for (Hit<Map> hit : raw) {
                ids.add(hit.id());
            }
            return List.copyOf(ids);
        } catch (IOException | ElasticsearchException error) {
            throw new SearchUnavailableException("Elasticsearch 列表查询不可用："
                    + error.getClass().getSimpleName(), error);
        }
    }

    /**
     * 查询指定 term 匹配且某字段存在（例如向量字段 exists）的文档 ID，用于同步对账。
     *
     * @param index       索引或别名
     * @param termField   term 字段
     * @param value       term 值
     * @param existsField 必须存在的字段
     * @param scope       服务端授权范围
     * @return 文档 ID 列表
     */
    public List<String> searchIdsWithTermAndExists(String index, String termField, Object value,
                                                   String existsField, SearchScope scope) {
        String target = requireIndex(index);
        if (!properties.isAllowedIndex(target)) {
            throw new IllegalArgumentException("索引未在允许清单中：" + target);
        }
        if (scope == null || scope.isDenied()) {
            return List.of();
        }
        List<String> known = properties.fieldsOf(target);
        if (!known.contains(termField) || !known.contains(existsField)) {
            throw new IllegalArgumentException("字段未在索引配置中声明：" + target);
        }
        List<Query> filters = new ArrayList<>();
        filters.add(Query.of(q -> q.term(t -> t.field(termField).value(fieldValue(value)))));
        filters.add(Query.of(q -> q.exists(e -> e.field(existsField))));
        scope.permissionFilter().ifPresent(filters::add);
        SearchRequest request = SearchRequest.of(s -> s.index(target)
                .query(Query.of(q -> q.bool(b -> b.filter(filters))))
                .size(10_000).source(src -> src.fetch(false)));
        try {
            SearchResponse<Map> response = client.search(request, Map.class);
            HitsMetadata<Map> metadata = response.hits();
            List<Hit<Map>> raw = metadata == null || metadata.hits() == null ? List.of() : metadata.hits();
            List<String> ids = new ArrayList<>(raw.size());
            for (Hit<Map> hit : raw) {
                ids.add(hit.id());
            }
            return List.copyOf(ids);
        } catch (IOException | ElasticsearchException error) {
            throw new SearchUnavailableException("Elasticsearch 对账查询不可用："
                    + error.getClass().getSimpleName(), error);
        }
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

    private static FieldValue fieldValue(Object value) {
        if (value instanceof String text) {
            return FieldValue.of(text);
        }
        if (value instanceof Number number) {
            return FieldValue.of(number.longValue());
        }
        if (value instanceof Boolean bool) {
            return FieldValue.of(bool);
        }
        throw new IllegalArgumentException("不支持的精确匹配值类型：" + value.getClass().getName());
    }
}
