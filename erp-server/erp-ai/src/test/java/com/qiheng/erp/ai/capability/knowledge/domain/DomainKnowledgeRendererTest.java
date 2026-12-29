package com.qiheng.erp.ai.capability.knowledge.domain;


import com.qiheng.erp.ai.agent.knowledge.renderer.DomainKnowledgeRenderer;
import com.qiheng.erp.ai.shared.text.TokenEstimator;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class DomainKnowledgeRendererTest {

    private static final int SOFT = 17000;
    private static final int OVERFLOW = 2000;
    private static final int HARD = 19000;

    private DomainKnowledgeBlock block(long id, String content, int sortOrder) {
        return new DomainKnowledgeBlock(id, 10, 1, null, "标题" + id, "文档 > 标题" + id, content,
                com.qiheng.erp.search.domain.KnowledgeTextUtils.sha256(content), TokenEstimator.estimate(content),
                sortOrder, true);
    }

    private int totalTokens(List<DomainKnowledgeBlock> blocks) {
        var rendered = DomainKnowledgeRenderer.render(blocks, 1_000_000, 0, List.of());
        assertThat(rendered.omittedIds()).isEmpty();
        return rendered.tokens();
    }

    /** 构造单块渲染总 token 数精确等于 target。 */
    private DomainKnowledgeBlock singleBlockAt(long id, int target) {
        int base = totalTokens(List.of(block(id, "字", 1)));
        int length = target - base + 1;
        assertThat(length).isPositive();
        DomainKnowledgeBlock candidate = block(id, "字".repeat(length), 1);
        assertThat(totalTokens(List.of(candidate))).isEqualTo(target);
        return candidate;
    }

    private DomainKnowledgeBlock blockAddingToTotal(long id, List<DomainKnowledgeBlock> existing, int targetTotal) {
        int base = totalTokens(concat(existing, List.of(block(id, "字", existing.size() + 1))));
        int length = targetTotal - base + 1;
        DomainKnowledgeBlock candidate = block(id, "字".repeat(length), existing.size() + 1);
        assertThat(totalTokens(concat(existing, List.of(candidate)))).isEqualTo(targetTotal);
        return candidate;
    }

    private List<DomainKnowledgeBlock> concat(List<DomainKnowledgeBlock> left, List<DomainKnowledgeBlock> right) {
        java.util.ArrayList<DomainKnowledgeBlock> list = new java.util.ArrayList<>(left);
        list.addAll(right);
        return list;
    }

    @Test
    void exactSoftAndHardBoundariesIncludeOrRejectWholeBlock() {
        DomainKnowledgeBlock b16999 = singleBlockAt(1, 16999);
        var r16999 = DomainKnowledgeRenderer.render(List.of(b16999), SOFT, OVERFLOW, List.of());
        assertThat(r16999.tokens()).isEqualTo(16999);
        assertThat(r16999.includedIds()).containsExactly(1L);
        assertThat(r16999.overflowUsed()).isFalse();

        DomainKnowledgeBlock b17000 = singleBlockAt(2, 17000);
        var r17000 = DomainKnowledgeRenderer.render(List.of(b17000), SOFT, OVERFLOW, List.of());
        assertThat(r17000.tokens()).isEqualTo(17000);
        assertThat(r17000.includedIds()).containsExactly(2L);
        assertThat(r17000.overflowUsed()).isFalse();

        DomainKnowledgeBlock b18999 = singleBlockAt(3, 18999);
        var r18999 = DomainKnowledgeRenderer.render(List.of(b18999), SOFT, OVERFLOW, List.of());
        assertThat(r18999.tokens()).isEqualTo(18999);
        assertThat(r18999.includedIds()).containsExactly(3L);
        assertThat(r18999.overflowUsed()).isTrue();

        DomainKnowledgeBlock b19000 = singleBlockAt(4, 19000);
        var r19000 = DomainKnowledgeRenderer.render(List.of(b19000), SOFT, OVERFLOW, List.of());
        assertThat(r19000.tokens()).isEqualTo(19000);
        assertThat(r19000.includedIds()).containsExactly(4L);
        assertThat(r19000.overflowUsed()).isTrue();

        DomainKnowledgeBlock b19001 = singleBlockAt(5, 19001);
        var r19001 = DomainKnowledgeRenderer.render(List.of(b19001), SOFT, OVERFLOW, List.of());
        assertThat(r19001.tokens()).isLessThanOrEqualTo(HARD);
        assertThat(r19001.includedIds()).isEmpty();
        assertThat(r19001.omittedIds()).containsExactly(5L);
        assertThat(r19001.text()).contains("领域知识补充提示", "5 标题5");
        assertThat(r19001.text().length()).isLessThan(b19001.content().length());
    }

    @Test
    void supplementHintAndNoticesAreCountedInBudget() {
        DomainKnowledgeBlock first = singleBlockAt(10, 500);
        DomainKnowledgeBlock second = blockAddingToTotal(11, List.of(first), 18950);
        DomainKnowledgeBlock third = block(12, "第三块内容。".repeat(10), 3);
        var rendered = DomainKnowledgeRenderer.render(List.of(first, second, third), SOFT, OVERFLOW, List.of());
        // 第一块+第二块本身 18950 <= 19000，但第三块提示也占预算，导致第二整块必须被拒绝。
        assertThat(rendered.tokens()).isLessThanOrEqualTo(HARD);
        assertThat(rendered.includedIds()).containsExactly(10L);
        assertThat(rendered.omittedIds()).containsExactly(11L, 12L);
        assertThat(rendered.text()).contains("领域知识补充提示", "11", "12");

        // 通知同样计费：19000 整块加短通知后超硬上限，整块被拒绝并保留通知。
        DomainKnowledgeBlock exact = singleBlockAt(20, HARD);
        String notice = "领域知识检索服务暂不可用，未能补充领域知识，请稍后重试。";
        var withNotice = DomainKnowledgeRenderer.render(List.of(exact), SOFT, OVERFLOW, List.of(notice));
        assertThat(withNotice.tokens()).isLessThanOrEqualTo(HARD);
        assertThat(withNotice.includedIds()).isEmpty();
        assertThat(withNotice.omittedIds()).containsExactly(20L);
        assertThat(withNotice.text()).contains(notice);

        // 主模型剩余容量更小：实际预算取交集，仍不溢出。
        int base = totalTokens(List.of(block(30, "字", 1)));
        DomainKnowledgeBlock large = block(30, "字".repeat(16000 - base + 1), 1);
        var constrained = DomainKnowledgeRenderer.render(List.of(large), SOFT, OVERFLOW, 12000, List.of());
        assertThat(constrained.tokens()).isLessThanOrEqualTo(12000);
        assertThat(constrained.includedIds()).isEmpty();
        assertThat(constrained.omittedIds()).containsExactly(30L);

        // 极小剩余预算只保留短提示或为空，绝不溢出。
        var tiny = DomainKnowledgeRenderer.render(List.of(large), SOFT, OVERFLOW, 8, List.of("提示"));
        assertThat(tiny.tokens()).isLessThanOrEqualTo(8);
        assertThat(TokenEstimator.estimate(tiny.text())).isEqualTo(tiny.tokens());
    }

    @Test
    void manyOmittedTitlesDoNotBlockLastBlockCrossingSoftBudget() {
        List<java.util.ArrayList<DomainKnowledgeBlock>> ignored = List.of();
        DomainKnowledgeBlock small = block(1, "第一块正文", 1);
        DomainKnowledgeBlock crossing = block(2, "字".repeat(16500), 2);
        // 额外 200 个短块只在省略提示中占少量 Token，不应导致第二块尚未尝试跨线就被停止。
        java.util.ArrayList<DomainKnowledgeBlock> blocks = new java.util.ArrayList<>();
        blocks.add(small);
        blocks.add(crossing);
        for (int index = 0; index < 200; index++) {
            blocks.add(block(100 + index, "短", index + 3));
        }
        var rendered = DomainKnowledgeRenderer.render(blocks, SOFT, OVERFLOW, List.of());
        assertThat(rendered.tokens()).isLessThanOrEqualTo(HARD);
        assertThat(rendered.includedIds()).contains(1L);
        // 16500 与大量省略提示合计可能超过 19000，因此要么整块拒绝并保留提示，要么包含且不溢出；
        // 关键是不能截断正文，也不能把已选第一块反向淘汰造成无知识输出。
        if (rendered.includedIds().contains(2L)) {
            assertThat(rendered.tokens()).isLessThanOrEqualTo(HARD);
        } else {
            assertThat(rendered.omittedIds()).contains(2L);
            assertThat(rendered.text()).contains("领域知识补充提示");
        }
    }

    @Test
    void s07BoundariesWithMultipleFollowingBlocksKeepWholeBlocksAndHintBudget() {
        // 前两块合计恰好 17000：下一整块允许在 19000 内跨软线，再后续块停止追加并进入提示。
        DomainKnowledgeBlock first = block(1, "第一块边界正文", 1);
        DomainKnowledgeBlock second = blockAddingToTotal(2, List.of(first), 17000);
        DomainKnowledgeBlock third = block(3, "第三块小正文", 3);
        var softCross = DomainKnowledgeRenderer.render(List.of(first, second, third), SOFT, OVERFLOW, List.of());
        assertThat(softCross.tokens()).isLessThanOrEqualTo(HARD);
        assertThat(softCross.includedIds()).containsExactly(1L, 2L);
        assertThat(softCross.omittedIds()).containsExactly(3L);
        assertThat(softCross.text()).contains("领域知识补充提示");

        // 前两块合计恰好 19000：计入后续块提示后超硬上限，整块向后拒绝，不截断正文。
        DomainKnowledgeBlock hardFirst = block(11, "硬边界第一块", 1);
        DomainKnowledgeBlock hardSecond = blockAddingToTotal(12, List.of(hardFirst), HARD);
        DomainKnowledgeBlock hardThird = block(13, "硬边界后续块", 3);
        var hardReject = DomainKnowledgeRenderer.render(List.of(hardFirst, hardSecond, hardThird), SOFT, OVERFLOW,
                List.of());
        assertThat(hardReject.tokens()).isLessThanOrEqualTo(HARD);
        assertThat(hardReject.includedIds()).containsExactly(11L);
        assertThat(hardReject.omittedIds()).containsExactly(12L, 13L);
        assertThat(hardReject.text()).contains("领域知识补充提示", "12", "13")
                .doesNotContain(hardSecond.content());
    }

    @Test
    void noticesOnlyAndEmptyCasesDoNotEmitEmptyHeader() {
        assertThat(DomainKnowledgeRenderer.render(List.of(), SOFT, OVERFLOW, List.of()).text()).isEmpty();
        var notice = DomainKnowledgeRenderer.render(List.of(), SOFT, OVERFLOW, List.of("本轮未新增领域知识。"));
        assertThat(notice.text()).contains("本轮未新增领域知识");
        assertThat(notice.tokens()).isEqualTo(TokenEstimator.estimate(notice.text()));
        assertThat(notice.text()).doesNotContain("【领域知识使用说明】");
    }
}
