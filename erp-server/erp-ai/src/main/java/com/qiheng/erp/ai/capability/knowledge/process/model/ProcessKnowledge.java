package com.qiheng.erp.ai.capability.knowledge.process.model;

import java.util.List;

/**
 * 操作流程知识完整文档：PROCESS 为流程公共规则，OPERATION 为单项操作规则。
 * 字段与 MySQL 权威文档表一一对应，不含检索分数、向量或展示文本。
 */
public record ProcessKnowledge(long id, String knowledgeType, String processCode, String operationCode,
                               String name, List<String> aliases, String description, String content,
                               int version, int status) {

    public ProcessKnowledge {
        knowledgeType = knowledgeType == null ? "" : knowledgeType.trim();
        processCode = processCode == null ? "" : processCode.trim();
        operationCode = operationCode == null ? "" : operationCode.trim();
        name = name == null ? "" : name.trim();
        aliases = aliases == null ? List.of() : List.copyOf(aliases);
        description = description == null ? "" : description;
        content = content == null ? "" : content;
    }

    public boolean isProcess() {
        return "PROCESS".equals(knowledgeType);
    }

    public boolean isEnabled() {
        return status == 1;
    }
}
