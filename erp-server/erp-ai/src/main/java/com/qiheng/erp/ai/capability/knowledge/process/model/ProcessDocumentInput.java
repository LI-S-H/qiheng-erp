package com.qiheng.erp.ai.capability.knowledge.process.model;

import java.util.List;

/** 流程知识导入/更新输入：每份文档必须包含完整正文和用于检索/向量化的描述。 */
public record ProcessDocumentInput(String knowledgeType, String processCode, String operationCode,
                                   String name, List<String> aliases, String description, String content) {
}
