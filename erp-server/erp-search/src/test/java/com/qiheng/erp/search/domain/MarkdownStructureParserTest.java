package com.qiheng.erp.search.domain;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class MarkdownStructureParserTest {

    private final MarkdownStructureParser parser = new MarkdownStructureParser();

    @Test
    void normalizesBomAndLineEndingsAndKeepsFullContent() {
        String source = "\uFEFF# 标题\r\n\r\n正文\r\n第二行\r结尾";
        String normalized = MarkdownStructureParser.normalize(source);
        assertThat(normalized).isEqualTo("# 标题\n\n正文\n第二行\n结尾");
        DocumentSection root = parser.parse(source);
        DocumentSection h1 = root.children().getFirst();
        assertThat(h1.title()).isEqualTo("标题");
        assertThat(h1.directContent()).isEqualTo("正文\n第二行\n结尾");
    }

    @Test
    void handlesSameTitleUnderDifferentParentsNoBodyIntermediateAndCodeFence() {
        String markdown = """
                前言

                # 采购与销售

                总述

                ## 采购

                ### 交期

                采购交期指供应商发货到入库的时间。

                ## 销售

                ### 交期

                销售交期指客户下单到发货的时间。

                ```md
                ## 代码里的井号不是标题
                ```

                ## 空节

                ## 表格

                | 项目 | 说明 |
                | --- | --- |
                | 交期 | 采购与销售含义不同 |

                > 引用中的 # 也不是标题
                """;
        DocumentSection root = parser.parse(markdown);
        assertThat(root.directContent()).isEqualTo("前言");
        assertThat(root.children()).hasSize(1);
        DocumentSection h1 = root.children().getFirst();
        assertThat(h1.title()).isEqualTo("采购与销售");
        assertThat(h1.directContent()).isEqualTo("总述");
        assertThat(h1.children()).extracting(DocumentSection::title).containsExactly("采购", "销售", "空节", "表格");
        DocumentSection purchase = h1.children().get(0);
        DocumentSection sales = h1.children().get(1);
        assertThat(purchase.directContent()).isEmpty();
        assertThat(purchase.children()).extracting(DocumentSection::title).containsExactly("交期");
        assertThat(purchase.children().getFirst().path()).isEqualTo("采购与销售 > 采购 > 交期");
        assertThat(sales.children().getFirst().path()).isEqualTo("采购与销售 > 销售 > 交期");
        assertThat(sales.subtreeContent()).contains("```md", "代码里的井号不是标题");
        assertThat(h1.children().get(2).directContent()).isEmpty();
        assertThat(h1.children().get(3).directContent()).contains("| 交期 |", "> 引用中的 # 也不是标题");
    }

    @Test
    void handlesHeadingLevelSkipSetextAndAllSevenSectionsAndTable() {
        String markdown = """
                文档标题
                ========

                说明。

                ### 跳级标题

                内容一。

                ## 二级

                内容二。

                #### 四级

                内容三。

                ## 同名

                A

                ## 同名

                B

                | 列一 | 列二 |
                | --- | --- |
                | 值一 | 值二 |
                """;
        DocumentSection root = parser.parse(markdown);
        DocumentSection h1 = root.children().getFirst();
        assertThat(h1.level()).isEqualTo(1);
        assertThat(h1.title()).isEqualTo("文档标题");
        assertThat(h1.directContent()).isEqualTo("说明。");
        assertThat(h1.children()).hasSize(4);
        assertThat(h1.children().get(0).level()).isEqualTo(3);
        assertThat(h1.children().get(0).directContent()).isEqualTo("内容一。");
        assertThat(h1.children().get(1).title()).isEqualTo("二级");
        assertThat(h1.children().get(1).children().getFirst().level()).isEqualTo(4);
        List<DocumentSection> same = h1.children().subList(1, 4);
        assertThat(same).extracting(DocumentSection::title).containsExactly("二级", "同名", "同名");
        long headings = count(h1);
        assertThat(headings).isEqualTo(6);
    }

    @Test
    void atxHeadingFollowedByHorizontalRuleKeepsRuleAsDirectContent() {
        DocumentSection root = parser.parse("# 标题\n\n---\n\n正文内容。\n\n## 二级\n\n---\n\n二级正文。");
        DocumentSection h1 = root.children().getFirst();
        assertThat(h1.directContent()).contains("---", "正文内容。");
        assertThat(h1.children().getFirst().directContent()).contains("---", "二级正文。");
    }

    private long count(DocumentSection section) {
        long count = section.title().isBlank() ? 0 : 1;
        for (DocumentSection child : section.children()) {
            count += count(child);
        }
        return count;
    }
}
