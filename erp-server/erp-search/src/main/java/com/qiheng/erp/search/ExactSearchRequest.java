package com.qiheng.erp.search;

import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import com.qiheng.erp.search.model.SearchRequestSpec;
import lombok.Builder;
import lombok.Getter;
import lombok.experimental.Accessors;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 精确值检索请求：每个字段分别做 terms 匹配，字段间为 OR（至少一个字段命中）。
 *
 * <p>精确匹配通常使用 {@code name.keyword}、{@code aliases.keyword} 等 keyword 字段。</p>
 */
@Getter
@Accessors(fluent = true)
@Builder
public class ExactSearchRequest implements SearchRequestSpec {

    /** 目标索引或别名。 */
    private final String index;

    /** 精确匹配字段列表。 */
    private final List<String> fields;

    /** 待匹配的值列表。 */
    private final List<Object> values;

    /** 原生业务查询替换项，仅供特殊查询扩展。 */
    private final Query nativeQuery;

    /** 业务过滤条件。 */
    private final List<Query> filters;

    /** 返回字段；为空时返回全部字段。 */
    private final List<String> sourceFields;

    /** 返回条数；0 表示使用默认值。 */
    private final int topK;

    /** 单次查询超时毫秒；为空时使用配置默认值。 */
    private final Long timeoutMillis;

    /** 提供可追加字段与值的 Builder。 */
    public static class ExactSearchRequestBuilder {
        private List<String> fields = new ArrayList<>();
        private List<Object> values = new ArrayList<>();
        private List<Query> filters = new ArrayList<>();
        private List<String> sourceFields = new ArrayList<>();

        public ExactSearchRequestBuilder field(String field) {
            if (field != null) {
                fields.add(field);
            }
            return this;
        }

        public ExactSearchRequestBuilder fields(String... values) {
            if (values != null) {
                fields.addAll(Arrays.asList(values));
            }
            return this;
        }

        public ExactSearchRequestBuilder fields(List<String> values) {
            this.fields = values == null ? new ArrayList<>() : new ArrayList<>(values);
            return this;
        }

        public ExactSearchRequestBuilder value(Object value) {
            if (value != null) {
                values.add(value);
            }
            return this;
        }

        public ExactSearchRequestBuilder values(List<?> input) {
            this.values = input == null ? new ArrayList<>() : new ArrayList<>(input);
            return this;
        }

        public ExactSearchRequestBuilder values(Object... input) {
            if (input != null) {
                values.addAll(Arrays.asList(input));
            }
            return this;
        }

        public ExactSearchRequestBuilder filter(Query value) {
            if (value != null) {
                filters.add(value);
            }
            return this;
        }

        public ExactSearchRequestBuilder filters(List<Query> input) {
            this.filters = input == null ? new ArrayList<>() : new ArrayList<>(input);
            return this;
        }

        public ExactSearchRequestBuilder sourceFields(List<String> input) {
            this.sourceFields = input == null ? new ArrayList<>() : new ArrayList<>(input);
            return this;
        }
    }
}
