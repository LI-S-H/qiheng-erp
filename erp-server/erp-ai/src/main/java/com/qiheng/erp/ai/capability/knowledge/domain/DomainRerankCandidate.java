package com.qiheng.erp.ai.capability.knowledge.domain;

/** 领域评分候选，id 为数据库全局块 ID，content 为检索正文。 */
public record DomainRerankCandidate(long id, String content) {
}
