package com.qiheng.erp.search.rerank;

/**
 * 重排候选。
 *
 * @param id      业务侧唯一标识，由模型返回 index 映射回来
 * @param content 候选名称、定义和业务关键词
 */
public record RerankCandidate(String id, String content) {
}
