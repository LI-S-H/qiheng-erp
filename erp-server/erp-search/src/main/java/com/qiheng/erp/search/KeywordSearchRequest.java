package com.qiheng.erp.search;

import co.elastic.clients.elasticsearch._types.query_dsl.Operator;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import com.qiheng.erp.search.model.FieldWeight;
import com.qiheng.erp.search.model.SearchRequestSpec;
import lombok.Builder;
import lombok.Getter;
import lombok.experimental.Accessors;

import java.util.ArrayList;
import java.util.List;

/**
 * BM25 关键词检索请求。
 *
 * <p>使用 Lombok Builder 构造；{@link Builder#field(String, float)} 用于依次追加带权字段，
 * {@link Builder#filter(Query)} 直接接收官方 Query。复杂查询可通过 {@code nativeQuery}
 * 传入，授权范围仍由公共服务在外层 bool.filter 统一附加。</p>
 */
@Getter
@Accessors(fluent = true)
@Builder
public class KeywordSearchRequest implements SearchRequestSpec {

    /** 目标索引或别名。 */
    private final String index;

    /** 查询文本；与 nativeQuery 至少提供一个。 */
    private final String query;

    /** 搜索字段与权重。 */
    private final List<FieldWeight> fields;

    /** 多字段查询操作符，为空时使用 OR。 */
    private final Operator operator;

    /** 可选 minimum_should_match。 */
    private final String minimumShouldMatch;

    /** 原生业务查询，不能携带授权过滤。 */
    private final Query nativeQuery;

    /** 业务过滤条件，公共层会与授权过滤一起放入外层 bool.filter。 */
    private final List<Query> filters;

    /** 返回字段；为空时返回全部字段。 */
    private final List<String> sourceFields;

    /** 返回条数；0 表示使用默认值。 */
    private final int topK;

    /** 单次查询超时毫秒；为空时使用配置默认值。 */
    private final Long timeoutMillis;

    /** 提供可直接追加字段权重的 Builder。 */
    public static class KeywordSearchRequestBuilder {
        private List<FieldWeight> fields = new ArrayList<>();
        private List<Query> filters = new ArrayList<>();
        private List<String> sourceFields = new ArrayList<>();

        public KeywordSearchRequestBuilder field(String field, float weight) {
            fields.add(new FieldWeight(field, weight));
            return this;
        }

        public KeywordSearchRequestBuilder fields(List<FieldWeight> values) {
            this.fields = values == null ? new ArrayList<>() : new ArrayList<>(values);
            return this;
        }

        public KeywordSearchRequestBuilder filter(Query value) {
            if (value != null) {
                filters.add(value);
            }
            return this;
        }

        public KeywordSearchRequestBuilder filters(List<Query> values) {
            this.filters = values == null ? new ArrayList<>() : new ArrayList<>(values);
            return this;
        }

        public KeywordSearchRequestBuilder sourceFields(List<String> values) {
            this.sourceFields = values == null ? new ArrayList<>() : new ArrayList<>(values);
            return this;
        }
    }
}
