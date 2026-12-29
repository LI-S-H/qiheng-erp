package com.qiheng.erp.search;

import co.elastic.clients.elasticsearch._types.FieldValue;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.elasticsearch._types.query_dsl.TermsQueryField;
import co.elastic.clients.json.JsonData;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

/**
 * 直接生成官方 Elasticsearch Query 的过滤器工具。
 *
 * <p>不引入自定义过滤条件模型：所有方法返回官方 {@link Query}，调用方也可以直接构造
 * Query 并通过请求的 {@code filter} 传入，公共层只负责把它们放进外层 bool.filter。</p>
 */
public final class SearchFilters {

    private SearchFilters() {
    }

    public static Query eq(String field, Object value) {
        String name = requireField(field);
        if (value == null) {
            throw new IllegalArgumentException("过滤值不能为空");
        }
        if (value instanceof String || value instanceof Boolean || value instanceof Number) {
            return Query.of(q -> q.term(t -> t.field(name).value(value(value))));
        }
        throw new IllegalArgumentException("不支持的过滤值类型：" + value.getClass().getName());
    }

    public static Query in(String field, Collection<?> values) {
        String name = requireField(field);
        if (values == null || values.isEmpty()) {
            // 空集合必须等价于不匹配，不能退化成省略条件导致全量查询。
            return matchNone();
        }
        List<FieldValue> list = new ArrayList<>(values.size());
        for (Object item : values) {
            if (item == null) {
                throw new IllegalArgumentException("过滤值不能为空");
            }
            if (!(item instanceof String || item instanceof Boolean || item instanceof Number)) {
                throw new IllegalArgumentException("不支持的过滤值类型：" + item.getClass().getName());
            }
            list.add(value(item));
        }
        return Query.of(q -> q.terms(t -> t.field(name)
                .terms(TermsQueryField.of(f -> f.value(list)))));
    }

    public static Query gte(String field, Object value) {
        String name = requireField(field);
        JsonData data = rangeValue(value);
        return Query.of(q -> q.range(r -> r.untyped(u -> u.field(name).gte(data))));
    }

    public static Query gt(String field, Object value) {
        String name = requireField(field);
        JsonData data = rangeValue(value);
        return Query.of(q -> q.range(r -> r.untyped(u -> u.field(name).gt(data))));
    }

    public static Query lte(String field, Object value) {
        String name = requireField(field);
        JsonData data = rangeValue(value);
        return Query.of(q -> q.range(r -> r.untyped(u -> u.field(name).lte(data))));
    }

    public static Query lt(String field, Object value) {
        String name = requireField(field);
        JsonData data = rangeValue(value);
        return Query.of(q -> q.range(r -> r.untyped(u -> u.field(name).lt(data))));
    }

    public static Query exists(String field) {
        String name = requireField(field);
        return Query.of(q -> q.exists(e -> e.field(name)));
    }

    public static Query matchAll() {
        return Query.of(q -> q.matchAll(m -> m));
    }

    public static Query matchNone() {
        return Query.of(q -> q.matchNone(m -> m));
    }

    private static FieldValue value(Object value) {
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
        throw new IllegalArgumentException("不支持的过滤值类型：" + value.getClass().getName());
    }

    private static JsonData rangeValue(Object value) {
        if (value == null) {
            throw new IllegalArgumentException("范围过滤值不能为空");
        }
        if (!(value instanceof String || value instanceof Number)) {
            throw new IllegalArgumentException("不支持的范围过滤值类型：" + value.getClass().getName());
        }
        return JsonData.of(value);
    }

    private static String requireField(String field) {
        if (field == null || field.isBlank()) {
            throw new IllegalArgumentException("字段名不能为空");
        }
        return field.trim();
    }
}
