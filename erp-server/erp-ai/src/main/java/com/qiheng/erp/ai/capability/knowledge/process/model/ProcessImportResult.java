package com.qiheng.erp.ai.capability.knowledge.process.model;

import com.qiheng.erp.ai.capability.knowledge.process.index.ProcessSyncReport;

/** 流程知识文档导入/状态变更结果。 */
public record ProcessImportResult(Long id, String knowledgeType, String processCode, String operationCode,
                                  Integer version, boolean skipped, boolean success, String error,
                                  ProcessSyncReport sync) {
}
