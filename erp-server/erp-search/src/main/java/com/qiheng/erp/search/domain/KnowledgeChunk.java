package com.qiheng.erp.search.domain;

import java.util.Objects;

/**
 * 切片后的临时知识块，不包含数据库 ID。
 *
 * <p>合法形态只有三种：完整父块（searchable=false、parentKey=null）、检索子块
 * （searchable=true、parentKey 非空）和独立块（searchable=true、parentKey=null）。
 * 非法组合在构造时拒绝，避免嵌套父块进入后续入库流程。</p>
 */
public final class KnowledgeChunk {

    private final String clientKey;
    private final String parentKey;
    private final String title;
    private final String sectionPath;
    private final String content;
    private final String contentHash;
    private final int tokenCount;
    private final boolean searchable;
    private final int sortOrder;

    public KnowledgeChunk(String clientKey, String parentKey, String title, String sectionPath,
                          String content, int tokenCount, boolean searchable, int sortOrder) {
        if (clientKey == null || clientKey.isBlank()) {
            throw new IllegalArgumentException("临时块键不能为空");
        }
        if (title == null || title.isBlank()) {
            throw new IllegalArgumentException("块标题不能为空");
        }
        if (sectionPath == null || sectionPath.isBlank()) {
            throw new IllegalArgumentException("章节路径不能为空");
        }
        if (content == null || content.isBlank()) {
            throw new IllegalArgumentException("块正文不能为空");
        }
        if (tokenCount < 1) {
            throw new IllegalArgumentException("块 token 数必须大于零");
        }
        if (sortOrder < 1) {
            throw new IllegalArgumentException("排序号必须从 1 开始");
        }
        if (!searchable && parentKey != null) {
            throw new IllegalArgumentException("禁止嵌套父块：父块不能有父键");
        }
        if (searchable && parentKey != null && parentKey.equals(clientKey)) {
            throw new IllegalArgumentException("块不能以自身为父块");
        }
        this.clientKey = clientKey;
        this.parentKey = parentKey;
        this.title = title;
        this.sectionPath = sectionPath;
        this.content = content;
        this.contentHash = KnowledgeTextUtils.sha256(content);
        this.tokenCount = tokenCount;
        this.searchable = searchable;
        this.sortOrder = sortOrder;
    }

    public String clientKey() {
        return clientKey;
    }

    public String parentKey() {
        return parentKey;
    }

    public String title() {
        return title;
    }

    public String sectionPath() {
        return sectionPath;
    }

    public String content() {
        return content;
    }

    public String contentHash() {
        return contentHash;
    }

    public int tokenCount() {
        return tokenCount;
    }

    public boolean searchable() {
        return searchable;
    }

    public boolean parent() {
        return !searchable;
    }

    public int sortOrder() {
        return sortOrder;
    }

    @Override
    public boolean equals(Object other) {
        if (this == other) {
            return true;
        }
        if (!(other instanceof KnowledgeChunk chunk)) {
            return false;
        }
        return tokenCount == chunk.tokenCount && searchable == chunk.searchable && sortOrder == chunk.sortOrder
                && Objects.equals(clientKey, chunk.clientKey) && Objects.equals(parentKey, chunk.parentKey)
                && Objects.equals(title, chunk.title) && Objects.equals(sectionPath, chunk.sectionPath)
                && Objects.equals(content, chunk.content) && Objects.equals(contentHash, chunk.contentHash);
    }

    @Override
    public int hashCode() {
        return Objects.hash(clientKey, parentKey, title, sectionPath, content, contentHash, tokenCount,
                searchable, sortOrder);
    }
}
