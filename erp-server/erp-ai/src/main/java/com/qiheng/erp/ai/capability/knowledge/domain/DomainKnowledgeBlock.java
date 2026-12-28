package com.qiheng.erp.ai.capability.knowledge.domain;

import java.util.List;

/**
 * 会话领域知识 Map 中的单个完整块，键为实际块 ID。
 *
 * <p>父块 searchable=false 且 parentId=null；检索子块或独立块 searchable=true。
 * 字段为 JSON 持久化兼容的稳定白名单，不含向量或完整 System 文本。</p>
 */
public record DomainKnowledgeBlock(long id, long documentId, int documentVersion, Long parentId,
                                   String title, String sectionPath, String content, String contentHash,
                                   int tokenCount, int sortOrder, boolean searchable) {

    public DomainKnowledgeBlock {
        if (title == null) {
            title = "";
        }
        if (sectionPath == null) {
            sectionPath = title;
        }
        if (content == null) {
            content = "";
        }
        if (contentHash == null) {
            contentHash = "";
        }
    }

    /** 来源标签，供渲染和工具结果展示。 */
    public String sourceLabel() {
        return "ID " + id + "｜文档 " + documentId + " v" + documentVersion;
    }

    public DomainKnowledgeBlock withDocumentVersion(int version) {
        return new DomainKnowledgeBlock(id, documentId, version, parentId, title, sectionPath, content,
                contentHash, tokenCount, sortOrder, searchable);
    }

    public static List<DomainKnowledgeBlock> sortByOriginalOrder(List<DomainKnowledgeBlock> blocks) {
        return blocks.stream().sorted(java.util.Comparator.comparingInt(DomainKnowledgeBlock::sortOrder)
                .thenComparingLong(DomainKnowledgeBlock::id)).toList();
    }
}
