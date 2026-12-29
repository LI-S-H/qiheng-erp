package com.qiheng.erp.search.model;

import java.util.List;

/**
 * 批量检索结果；每一路按请求顺序保留，成功与失败互不串位。
 *
 * @param tookMillis 整批查询耗时
 * @param routes     与请求列表一一对应的路由结果
 * @param <T>        文档类型
 */
public record MultiSearchResult<T>(long tookMillis, List<Route<T>> routes) {

    public MultiSearchResult {
        routes = routes == null ? List.of() : List.copyOf(routes);
    }

    /**
     * 单路检索结果。
     *
     * @param index  请求在原列表中的从 0 开始位置
     * @param result 成功时的结果
     * @param error  失败时的错误信息
     * @param <T>    文档类型
     */
    public record Route<T>(int index, SearchResult<T> result, String error) {

        public boolean failed() {
            return error != null;
        }

        /** 失败时返回正常零命中，避免调用方把局部失败当成数据为零。 */
        public SearchResult<T> resultOrEmpty() {
            return result == null ? SearchResult.empty() : result;
        }
    }
}
