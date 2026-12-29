package com.qiheng.erp.ai.agent.knowledge.renderer;

import com.qiheng.erp.ai.capability.knowledge.common.model.KnowledgeOmissionHint;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class ProcessKnowledgeRendererTest {

    private static ProcessKnowledge knowledge(long id, String type, String name, int version, String content) {
        return new ProcessKnowledge(id, type, "PURCHASE_ORDER", "PROCESS".equals(type) ? "" : "CREATE", name,
                List.of(), "说明", content, version, 1);
    }

    @Test
    void rendersTemplateWithoutInternalIdsAndNumbersSections() {
        var process = knowledge(3001, "PROCESS", "采购订单流程", 2, "状态从草稿到完成。");
        var op = knowledge(3002, "OPERATION", "创建采购订单", 1, "仅草稿状态可修改。");
        var rendered = ProcessKnowledgeRenderer.render(List.of(process, op), 10000, 2000, List.of());

        assertThat(rendered.text()).contains("【ERP 操作流程知识】", "不得将尚未执行的操作描述为已经完成。",
                "一、采购订单流程", "状态从草稿到完成。", "二、创建采购订单", "仅草稿状态可修改。");
        assertThat(rendered.text()).doesNotContain("3001", "3002", "PURCHASE_ORDER", "版本");
        assertThat(rendered.includedIds()).containsExactly(3001L, 3002L);
        assertThat(rendered.omittedIds()).isEmpty();
        assertThat(rendered.tokens()).isEqualTo(
                com.qiheng.erp.ai.shared.text.TokenEstimator.estimate(rendered.text()));
        assertThat(rendered.overflowUsed()).isFalse();
    }

    @Test
    void overflowsLastWholeRuleIntoGraceAndOmitsBeyondHardLimitWithHints() {
        String large = "规则".repeat(500);
        var first = knowledge(1, "PROCESS", "流程一", 1, large);
        var second = knowledge(2, "OPERATION", "操作二", 1, large);
        var rendered = ProcessKnowledgeRenderer.render(List.of(first, second), 1000, 500, List.of());
        assertThat(rendered.includedIds()).containsExactly(1L);
        assertThat(rendered.overflowUsed()).isTrue();
        assertThat(rendered.text()).contains("一、流程一", "ID 2：操作二");
        assertThat(rendered.omittedIds()).containsExactly(2L);

        var tooLarge = ProcessKnowledgeRenderer.render(List.of(first, second), 100, 50, List.of());
        assertThat(tooLarge.includedIds()).isEmpty();
        assertThat(tooLarge.text()).contains("本轮未注入的操作流程知识", "ID 1：流程一", "ID 2：操作二",
                "search_process_knowledge");
    }

    @Test
    void rendersPromptHintsWithUpdatedVersionWordingAndNotices() {
        var hints = List.of(new KnowledgeOmissionHint(3005, "取消采购订单", 4, true));
        var rendered = ProcessKnowledgeRenderer.render(List.of(), 10000, 2000, -1, List.of(), hints);
        assertThat(rendered.text()).contains("已更新", "ID 3005：取消采购订单", "未能提供完整正文。");
        assertThat(rendered.omittedIds()).containsExactly(3005L);

        var fresh = ProcessKnowledgeRenderer.render(List.of(), 10000, 2000, -1, List.of(),
                List.of(new KnowledgeOmissionHint(3006, "提交采购订单", 1, false)));
        assertThat(fresh.text()).contains("以下知识已检索到", "ID 3006：提交采购订单");
        assertThat(fresh.text()).doesNotContain("已更新");

        var notice = ProcessKnowledgeRenderer.render(List.of(), 10000, 2000, -1,
                List.of("本轮未新增操作流程知识。"), List.of());
        assertThat(notice.text()).isEqualTo("【操作流程知识提示】本轮未新增操作流程知识。");
    }

    @Test
    void keepsHardLimitAndFallsBackWhenBudgetVerySmall() {
        String large = "规则".repeat(200);
        var item = knowledge(1, "PROCESS", "流程", 1, large);
        var rendered = ProcessKnowledgeRenderer.render(List.of(item, item), 100, 0, List.of());
        assertThat(rendered.tokens()).isLessThanOrEqualTo(100);
        assertThat(rendered.includedIds()).isEmpty();
        assertThat(rendered.text()).contains("search_process_knowledge");
    }
}
