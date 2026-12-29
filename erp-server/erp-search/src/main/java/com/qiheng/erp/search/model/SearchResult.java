package com.qiheng.erp.search.model;

import java.util.List;

/**
 * 统一泛型查询结果。
 *
 * @param tookMillis        Elasticsearch 报告的查询耗时
 * @param totalHits         总命中数，未要求统计时为空
 * @param totalHitsRelation 总数关系：eq / gte
 * @param hits              按排名排序的命中
 * @param <T>               文档类型
 */
public record SearchResult<T>(long tookMillis, Long totalHits, String totalHitsRelation, List<SearchHit<T>> hits) {

    public SearchResult {
        hits = hits == null ? List.of() : List.copyOf(hits);
    }

    /** 正常零命中结果，与查询异常区分。 */
    public static <T> SearchResult<T> empty() {
        return new SearchResult<>(0L, 0L, "eq", List.of());
    }
}
