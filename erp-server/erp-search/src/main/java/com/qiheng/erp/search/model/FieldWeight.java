package com.qiheng.erp.search.model;

/**
 * 检索字段及权重。
 *
 * @param field  字段名
 * @param weight 正数权重
 */
public record FieldWeight(String field, float weight) {
}
