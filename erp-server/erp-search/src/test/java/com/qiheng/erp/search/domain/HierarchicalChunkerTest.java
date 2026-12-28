package com.qiheng.erp.search.domain;

import org.junit.jupiter.api.Test;

import java.util.HashSet;
import java.util.List;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class HierarchicalChunkerTest {

    private final MarkdownStructureParser parser = new MarkdownStructureParser();
    private final HierarchicalChunker chunker = new HierarchicalChunker();
    private final ChunkingOptions options = ChunkingOptions.defaults();

    private int tokens(String text) {
        return Math.max(1, text.length());
    }

    @Test
    void shortDocumentCreatesSingleIndependentBlockWithoutHeadingCopy() {
        DocumentSection root = parser.parse("# 标题\n\n仓库可用量等于账面量减预占。\n");
        List<KnowledgeChunk> chunks = chunker.chunk(root, options, this::tokens);
        assertThat(chunks).hasSize(1);
        KnowledgeChunk chunk = chunks.getFirst();
        assertThat(chunk.searchable()).isTrue();
        assertThat(chunk.parentKey()).isNull();
        assertThat(chunk.title()).isEqualTo("标题");
        assertThat(chunk.sectionPath()).isEqualTo("标题");
        assertThat(chunk.content()).isEqualTo("仓库可用量等于账面量减预占。");
    }

    @Test
    void rootPreambleAndHeadingsArePreservedInOrder() {
        DocumentSection root = parser.parse("开头说明。\n\n# 文档\n\n总述。\n\n## 主题一\n\n内容一。\n");
        List<KnowledgeChunk> chunks = chunker.chunk(root, options, this::tokens);
        assertThat(chunks).extracting(KnowledgeChunk::content).containsExactly("开头说明。", "总述。", "内容一。");
        assertThat(chunks).allMatch(KnowledgeChunk::searchable);
        assertThat(chunks).extracting(KnowledgeChunk::sortOrder).containsExactly(1, 2, 3);
    }

    @Test
    void mediumTopicBecomesParentAndChildrenNeverNested() {
        String paragraphA = "甲".repeat(600);
        String paragraphB = "乙".repeat(600);
        String markdown = "# 文档\n\n## 库存积压管理\n\n" + paragraphA + "\n\n### 形成原因\n\n" + paragraphB
                + "\n";
        DocumentSection root = parser.parse(markdown);
        List<KnowledgeChunk> chunks = chunker.chunk(root, options, this::tokens);
        KnowledgeChunk parent = chunks.stream().filter(KnowledgeChunk::parent).findFirst().orElseThrow();
        assertThat(parent.searchable()).isFalse();
        assertThat(parent.parentKey()).isNull();
        assertThat(parent.tokenCount()).isEqualTo((paragraphA + "\n\n### 形成原因\n\n" + paragraphB).length());
        List<KnowledgeChunk> children = chunks.stream().filter(chunk -> parent.clientKey().equals(chunk.parentKey()))
                .toList();
        assertThat(children).isNotEmpty();
        assertThat(children).allMatch(KnowledgeChunk::searchable);
        assertThat(children).allMatch(chunk -> chunk.tokenCount() <= options.childMaxTokens());
        assertThat(chunks.stream().filter(KnowledgeChunk::parent)).hasSize(1);
        Set<String> keys = new HashSet<>();
        for (KnowledgeChunk chunk : chunks) {
            assertThat(keys.add(chunk.clientKey())).isTrue();
            if (chunk.parentKey() != null) {
                assertThat(chunk.parentKey()).isNotEqualTo(chunk.clientKey());
            }
        }
    }

    @Test
    void oversizedTopicProcessesDirectContentAndRecursesChildTopics() {
        String direct = "总述".repeat(200);
        String cause = "原因".repeat(800);
        String strategy = "策略".repeat(800);
        String markdown = "# 文档\n\n## 库存积压管理\n\n" + direct + "\n\n### 形成原因\n\n" + cause
                + "\n\n### 处理策略\n\n" + strategy + "\n";
        DocumentSection root = parser.parse(markdown);
        List<KnowledgeChunk> chunks = chunker.chunk(root, options, this::tokens);
        // 直属正文独立成块，两个子主题各自形成父块及子块，父块不嵌套。
        assertThat(chunks.stream().filter(chunk -> "库存积压管理".equals(chunk.title()) && chunk.searchable()))
                .isNotEmpty();
        long parents = chunks.stream().filter(KnowledgeChunk::parent).count();
        assertThat(parents).isGreaterThanOrEqualTo(2);
        for (KnowledgeChunk parent : chunks.stream().filter(KnowledgeChunk::parent).toList()) {
            assertThat(parent.tokenCount()).isLessThanOrEqualTo(options.parentMaxTokens());
            assertThat(parent.parentKey()).isNull();
        }
        assertThat(chunks).allMatch(chunk -> chunk.tokenCount() <= (chunk.parent()
                ? options.parentMaxTokens() : options.childMaxTokens()));
    }

    @Test
    void tableAndCodeKeepHeaderAndFencesAndRespectLimits() {
        StringBuilder rows = new StringBuilder("| 字段 | 含义 |\n| --- | --- |\n");
        for (int index = 0; index < 120; index++) {
            rows.append("| 字段").append(index).append(" | 解释").append(index).append(" |\n");
        }
        String table = rows.toString().strip();
        String code = "```java\n" + "int value = 1;\n".repeat(150) + "```";
        String markdown = "# 文档\n\n## 表\n\n" + table + "\n\n## 代码\n\n" + code + "\n";
        DocumentSection root = parser.parse(markdown);
        List<KnowledgeChunk> chunks = chunker.chunk(root, options, this::tokens);
        List<String> tableChildren = chunks.stream()
                .filter(chunk -> chunk.sectionPath().endsWith("表") && chunk.searchable())
                .map(KnowledgeChunk::content).toList();
        assertThat(tableChildren.size()).isGreaterThan(1);
        assertThat(tableChildren).allMatch(content -> content.startsWith("| 字段 | 含义 |\n| --- | --- |"));
        List<String> codeChildren = chunks.stream()
                .filter(chunk -> chunk.sectionPath().endsWith("代码") && chunk.searchable())
                .map(KnowledgeChunk::content).toList();
        assertThat(codeChildren.size()).isGreaterThan(1);
        assertThat(codeChildren).allMatch(content -> content.startsWith("```java") && content.endsWith("```"));
        assertThat(chunks).allMatch(chunk -> chunk.tokenCount() <= (chunk.parent()
                ? options.parentMaxTokens() : options.childMaxTokens()));
    }

    @Test
    void tableAfterExplanationParagraphPreservesPrefixAndHeader() {
        StringBuilder rows = new StringBuilder("说明段：下表列出字段含义。\n\n| 字段 | 含义 |\n| --- | --- |\n");
        for (int index = 0; index < 100; index++) {
            rows.append("| 字段").append(index).append(" | 解释").append(index).append(" |\n");
        }
        rows.append("\n表后补充说明。");
        DocumentSection root = parser.parse("# 文档\n\n## 说明表\n\n" + rows);
        List<KnowledgeChunk> chunks = chunker.chunk(root, options, this::tokens);
        List<String> contents = chunks.stream().filter(KnowledgeChunk::searchable)
                .map(KnowledgeChunk::content).toList();
        assertThat(contents).anyMatch(content -> content.startsWith("说明段：下表列出字段含义。"));
        assertThat(contents.stream().filter(content -> content.startsWith("| 字段 | 含义 |")).count())
                .isGreaterThan(1);
        assertThat(contents).anyMatch(content -> content.contains("表后补充说明。"));
        assertThat(contents.stream().filter(content -> content.startsWith("| 字段 | 含义 |"))
                .allMatch(content -> content.startsWith("| 字段 | 含义 |\n| --- | --- |")));
        assertThat(String.join("\n", contents)).contains("| 字段0 | 解释0 |", "| 字段99 | 解释99 |");
    }

    @Test
    void longContinuousTextCreatesLogicalParentsAndChildrenAndAvoidsDuplicate() {
        String body = "这是一个较长的业务规则说明，用于验证超长正文按语义拆分和父子关系。".repeat(120);
        DocumentSection root = parser.parse("# 文档\n\n## 长文\n\n" + body + "\n");
        List<KnowledgeChunk> chunks = chunker.chunk(root, options, this::tokens);
        assertThat(chunks.stream().filter(KnowledgeChunk::parent)).isNotEmpty();
        assertThat(chunks.stream().filter(KnowledgeChunk::parent).allMatch(chunk -> chunk.parentKey() == null))
                .isTrue();
        for (KnowledgeChunk parent : chunks.stream().filter(KnowledgeChunk::parent).toList()) {
            assertThat(chunks.stream().noneMatch(child -> child.searchable() && child.parentKey() != null
                    && child.parentKey().equals(parent.clientKey()) && child.content().equals(parent.content())))
                    .isTrue();
        }
        // 同一输入重复切分顺序和哈希稳定
        List<KnowledgeChunk> again = chunker.chunk(root, options, this::tokens);
        assertThat(again).extracting(KnowledgeChunk::contentHash, KnowledgeChunk::sortOrder)
                .containsExactlyElementsOf(chunks.stream()
                        .map(chunk -> org.assertj.core.groups.Tuple.tuple(chunk.contentHash(), chunk.sortOrder()))
                        .toList());
    }

    @Test
    void emptySectionsKeepAncestorPathInChildren() {
        String markdown = "# 文档\n\n## 空主题\n\n### 有内容\n\n知识点正文。\n";
        DocumentSection root = parser.parse(markdown);
        List<KnowledgeChunk> chunks = chunker.chunk(root, options, this::tokens);
        assertThat(chunks).hasSize(1);
        assertThat(chunks.getFirst().sectionPath()).isEqualTo("文档 > 空主题 > 有内容");
    }
}
