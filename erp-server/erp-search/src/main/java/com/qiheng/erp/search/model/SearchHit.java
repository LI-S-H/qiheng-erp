package com.qiheng.erp.search.model;

/**
 * 单条检索命中。
 *
 * @param id     Elasticsearch 文档标识
 * @param score  原始相关度分数，精确查询等场景可能为空
 * @param rank   本次结果内从 1 开始的排名
 * @param source 按调用方类型反序列化后的文档内容
 * @param <T>    文档类型
 */
public record SearchHit<T>(String id, Double score, int rank, T source) {
}
