package com.qiheng.erp.search.domain;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Markdown 文档章节节点。
 *
 * <p>保存标题、层级、完整路径、直属正文、当前标题下至同级或更高级标题前的完整原文和子章节。
 * 该类只描述文档结构，不依赖数据库、用户或模型。</p>
 */
public final class DocumentSection {

    private final String title;
    private final int level;
    private final String path;
    private final String directContent;
    private final String subtreeContent;
    private final int order;
    private final List<DocumentSection> children = new ArrayList<>();

    public DocumentSection(String title, int level, String path, String directContent,
                           String subtreeContent, int order) {
        this.title = title == null ? "" : title;
        this.level = level;
        this.path = path == null ? "" : path;
        this.directContent = directContent == null ? "" : directContent;
        this.subtreeContent = subtreeContent == null ? "" : subtreeContent;
        this.order = order;
    }

    public void addChild(DocumentSection child) {
        if (child != null) {
            children.add(child);
        }
    }

    public String title() {
        return title;
    }

    public int level() {
        return level;
    }

    public String path() {
        return path;
    }

    /** 当前标题下、第一个下级标题之前的直属正文（已去首尾空白）。 */
    public String directContent() {
        return directContent;
    }

    /** 当前标题下至下一个同级或更高级标题之前的完整原文（已去首尾空白，含后代标题行）。 */
    public String subtreeContent() {
        return subtreeContent;
    }

    public int order() {
        return order;
    }

    public List<DocumentSection> children() {
        return Collections.unmodifiableList(children);
    }

    public boolean hasChildren() {
        return !children.isEmpty();
    }

    @Override
    public String toString() {
        return "DocumentSection{" + "level=" + level + ", path='" + path + "', children=" + children.size() + '}';
    }
}
