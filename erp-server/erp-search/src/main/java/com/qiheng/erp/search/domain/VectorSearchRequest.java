package com.qiheng.erp.search.domain;

import co.elastic.clients.elasticsearch._types.query_dsl.Query;

import java.util.List;

/**
 * 向量 kNN 检索请求。
 *
 * @param index         目标索引或别名
 * @param queryVector   查询向量
 * @param topK          返回条数
 * @param numCandidates 近邻筛选候选数
 * @param filters       业务过滤条件（授权过滤由公共层附加）
 * @param sourceFields  返回字段；为空时返回除向量外的全部配置字段
 * @param timeoutMillis 查询超时毫秒，空使用配置默认值
 */
public record VectorSearchRequest(String index, List<Float> queryVector, int topK, int numCandidates,
                                  List<Query> filters, List<String> sourceFields, Long timeoutMillis) {

    public VectorSearchRequest {
        queryVector = queryVector == null ? List.of() : List.copyOf(queryVector);
        filters = filters == null ? List.of() : List.copyOf(filters);
        sourceFields = sourceFields == null ? List.of() : List.copyOf(sourceFields);
    }
}
