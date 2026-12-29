package com.qiheng.erp.ai.capability.knowledge.domain;

/**
 * 领域知识块的可信身份引用：只保存文档/版本/正文 Hash，供补读时回 MySQL 复核，
 * 不依赖智能体运行时对象。
 */
public record DomainBlockReference(long documentId, int version, String hash) {
}
