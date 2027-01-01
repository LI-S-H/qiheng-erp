package com.qiheng.erp.ai.agent.knowledge.budget;

import com.qiheng.erp.ai.agent.knowledge.context.KnowledgeOmissionState;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessTurnResult;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessTurnTrace;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ProcessKnowledgeAssemblerTest {

    private final ProcessKnowledgeAssembler assembler = new ProcessKnowledgeAssembler();

    private static ProcessKnowledge item(long id, String name, String content, int version) {
        return new ProcessKnowledge(id, "PROCESS", "PURCHASE_ORDER", "", name, List.of(), "说明", content,
                version, 1);
    }

    private static ProcessTurnResult result(Map<Long, ProcessKnowledge> existing,
                                             Map<Long, ProcessKnowledge> merged, Set<Long> added,
                                             Set<Long> invalid, boolean replace, int maxTokens, int overflow) {
        return new ProcessTurnResult(existing, merged, added, invalid, List.of(), replace, maxTokens, overflow,
                new ProcessTurnTrace("user_turn", null, null, List.copyOf(added), List.of(), List.copyOf(invalid),
                        List.of(), 1, ProcessTurnTrace.StageTiming.EMPTY));
    }

    @Test
    void admitsWithinNormalBudgetAndRemovesOmissionRecord() {
        var first = item(1, "采购订单流程", "流程正文", 2);
        var second = item(2, "取消采购订单", "操作正文", 1);
        var state = KnowledgeOmissionState.empty().withPrompted(KnowledgeOmissionState.PROCESS, 2, 1);
        var outcome = assembler.assemble(result(Map.of(1L, first), Map.of(1L, first, 2L, second),
                Set.of(2L), Set.of(), true, 10000, 2000), state);
        assertThat(outcome.runtime().contextMap()).containsOnlyKeys(1L, 2L);
        assertThat(outcome.runtime().addedIds()).containsExactly(2L);
        assertThat(outcome.omissionState().layerEntries(KnowledgeOmissionState.PROCESS)).isEmpty();
        assertThat(outcome.runtime().rendered().includedIds()).containsExactly(1L, 2L);
    }

    @Test
    void enforcesNormalBudgetOverflowGraceAndLazyOmissionUpdates() {
        String large = "规则".repeat(400);
        var existing = item(1, "已有流程", large, 1);
        var candidate = item(2, "新增规则", large, 3);
        int existingTokens = com.qiheng.erp.ai.agent.knowledge.renderer.ProcessKnowledgeRenderer
                .render(List.of(existing), 1_000_000, 0, List.of()).tokens();
        int normal = existingTokens + 200;
        var outcome = assembler.assemble(result(Map.of(1L, existing), Map.of(1L, existing, 2L, candidate),
                Set.of(2L), Set.of(), true, normal, 2000), KnowledgeOmissionState.empty());
        // 新知识进入最后一条宽限：完整加入并停止
        assertThat(outcome.runtime().contextMap()).containsOnlyKeys(1L, 2L);
        assertThat(outcome.runtime().rendered().overflowUsed()).isTrue();

        // 超过硬上限：不进入 Map，仅展示补读提示并懒更新版本
        var tooSmall = assembler.assemble(result(Map.of(1L, existing), Map.of(1L, existing, 2L, candidate),
                Set.of(2L), Set.of(), true, normal, 400), KnowledgeOmissionState.empty());
        assertThat(tooSmall.runtime().contextMap()).containsOnlyKeys(1L);
        assertThat(tooSmall.omissionState().version(KnowledgeOmissionState.PROCESS, 2)).hasValue(3);
        assertThat(tooSmall.runtime().rendered().text()).contains("ID 2：新增规则");
        assertThat(tooSmall.runtime().promptOmitted()).hasSize(1);

        // 同版本再次命中：静默跳过，不重复提示也不改变记录
        var repeat = assembler.assemble(result(Map.of(1L, existing), Map.of(1L, existing, 2L, candidate),
                Set.of(2L), Set.of(), true, normal, 400), tooSmall.omissionState());
        assertThat(repeat.runtime().promptOmitted()).isEmpty();
        assertThat(repeat.runtime().rendered().text()).doesNotContain("ID 2：新增规则");
        assertThat(repeat.omissionState().version(KnowledgeOmissionState.PROCESS, 2)).hasValue(3);

        // 新版本再次命中：重新提示并懒更新到新版本
        var upgraded = item(2, "新增规则", large, 4);
        var updated = assembler.assemble(result(Map.of(1L, existing), Map.of(1L, existing, 2L, upgraded),
                Set.of(2L), Set.of(), true, normal, 400), tooSmall.omissionState());
        assertThat(updated.runtime().promptOmitted()).singleElement()
                .satisfies(hint -> assertThat(hint.updated()).isTrue());
        assertThat(updated.runtime().rendered().text()).contains("已更新", "ID 2：新增规则");
        assertThat(updated.omissionState().version(KnowledgeOmissionState.PROCESS, 2)).hasValue(4);
    }

    @Test
    void skipsOversizedCandidateAndChecksShorterFollowingCandidate() {
        var existing = item(1, "已有流程", "短规则", 1);
        var huge = item(2, "超大规则", "规则".repeat(2000), 1);
        var small = item(3, "短规则", "短规则", 1);
        var outcome = assembler.assemble(result(Map.of(1L, existing),
                Map.of(1L, existing, 2L, huge, 3L, small), new LinkedHashSet<>(List.of(2L, 3L)), Set.of(),
                true, 1000, 0), KnowledgeOmissionState.empty());
        assertThat(outcome.runtime().contextMap()).containsOnlyKeys(1L, 3L);
        assertThat(outcome.runtime().contextMap()).doesNotContainKey(2L);
    }

    @Test
    void refreshedExistingOverHardLimitIsRemovedAndPromptedInsteadOfStayingUnrendered() {
        var hugeV2 = item(1, "采购订单流程", "规则".repeat(3000), 2);
        var outcome = assembler.assemble(result(Map.of(1L, hugeV2), Map.of(1L, hugeV2), Set.of(), Set.of(),
                true, 100, 0), KnowledgeOmissionState.empty());
        assertThat(outcome.runtime().contextMap()).isEmpty();
        assertThat(outcome.runtime().promptOmitted()).extracting(hint -> hint.id()).containsExactly(1L);
        assertThat(outcome.omissionState().version(KnowledgeOmissionState.PROCESS, 1)).hasValue(2);
        assertThat(outcome.runtime().rendered().text()).doesNotContain("规则规则规则");
    }

    @Test
    void cleansInvalidOmissionRefsAndKeepsMapOnRevalidate() {
        var existing = item(1, "已有流程", "正文", 1);
        var state = KnowledgeOmissionState.empty()
                .withPrompted(KnowledgeOmissionState.PROCESS, 9, 2)
                .withPrompted(KnowledgeOmissionState.PROCESS, 8, 1);
        var outcome = assembler.assemble(result(Map.of(1L, existing), Map.of(1L, existing),
                Set.of(), Set.of(8L), true, 10000, 2000), state);
        assertThat(outcome.omissionState().version(KnowledgeOmissionState.PROCESS, 8)).isEmpty();
        assertThat(outcome.omissionState().version(KnowledgeOmissionState.PROCESS, 9)).hasValue(2);

        var degraded = new ProcessTurnResult(Map.of(), Map.of(), Set.of(), Set.of(),
                List.of("暂时无法核实"), false, 10000, 2000, null);
        var revalidated = assembler.revalidate(degraded, outcome.omissionState());
        assertThat(revalidated.runtime().stateReplace()).isFalse();
        assertThat(revalidated.runtime().rendered().text()).contains("暂时无法核实");
        assertThat(revalidated.omissionState()).isSameAs(outcome.omissionState());
        // 恢复复核同样不让刷新后超硬上限的已有知识留在权威 Map
        var oversized = assembler.revalidate(result(Map.of(1L, item(1, "已有流程", "规则".repeat(3000), 2)),
                Map.of(1L, item(1, "已有流程", "规则".repeat(3000), 2)), Set.of(), Set.of(), true, 100, 0),
                KnowledgeOmissionState.empty());
        assertThat(oversized.runtime().contextMap()).isEmpty();
        assertThat(oversized.runtime().promptOmitted()).hasSize(1);
    }
}
