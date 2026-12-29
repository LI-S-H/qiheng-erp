package com.qiheng.erp.search.model;

import co.elastic.clients.elasticsearch._types.query_dsl.Query;

import java.util.List;

/** 关键词与精确检索请求的公共元数据，供批量检索统一校验和排序。 */
public interface SearchRequestSpec {
    String index();

    int topK();

    Long timeoutMillis();

    Query nativeQuery();

    List<Query> filters();

    List<String> sourceFields();
}
