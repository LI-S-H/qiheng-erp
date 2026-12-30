package com.qiheng.erp.ai.agent.knowledge.budget;

import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.context.KnowledgeOmissionState;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.hook.KnowledgeOmissionStateHook;
import com.qiheng.erp.ai.agent.knowledge.renderer.DomainKnowledgeRenderer;
import com.qiheng.erp.ai.agent.knowledge.renderer.MetricKnowledgeRenderer;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeBlock;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainTurnResult;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricExtraction;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricRetrievalTrace;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricTurnResult;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.ToolResponseMessage;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class KnowledgeAdmissionTest {

    private MetricDefinition metric(long id, String name, int version) {
        return new MetricDefinition(id, name, "指标定义" + id, "数量 / 天数", List.of(), List.of("按日统计"),
                "元", "warehouse", 1, version);
    }

    private MetricTurnResult metricResult(Map<Long, MetricDefinition> existing,
                                          Map<Long, MetricDefinition> merged, List<Long> addedOrder,
                                          int normal, int overflow, List<String> notices) {
        MetricRetrievalTrace trace = new MetricRetrievalTrace("问题", MetricExtraction.EMPTY, false, 0,
                List.of(), List.of(), List.of(), 0.7, false, false, null, 0, 0, 1, addedOrder, List.of());
        return new MetricTurnResult(existing, merged, Set.copyOf(addedOrder), Set.of(), notices, true,
                AuthorizedSchemaSnapshot.empty(), normal, overflow, false, null, trace);
    }

    private Map<Long, MetricDefinition> subMap(Map<Long, MetricDefinition> source, Long... ids) {
        Map<Long, MetricDefinition> result = new LinkedHashMap<>();
        for (Long id : ids) {
            result.put(id, source.get(id));
        }
        return result;
    }

    private int metricTokens(Map<Long, MetricDefinition> map, Set<Long> added, List<String> notices) {
        return MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, map, Set.of(), Map.of(),
                1_000_000, 0, notices, added, false, null, null).tokens();
    }

    @Test
    void metricAdmissionRespectsNormalOverflowAndTriesShorterCandidateAfterHardRejection() {
        MetricDefinition a = metric(1, "指标甲", 1);
        MetricDefinition b = metric(2, "指标乙", 1);
        MetricDefinition c = metric(3, "指标丙", 1);
        Map<Long, MetricDefinition> merged = new LinkedHashMap<>();
        merged.put(1L, a);
        merged.put(2L, b);
        merged.put(3L, c);
        int tokensAll = metricTokens(merged, Set.of(1L, 2L, 3L), List.of());
        int tokensAB = metricTokens(subMap(merged, 1L, 2L), Set.of(1L, 2L), List.of());

        // 正常预算内全部加入
        var normalOutcome = new MetricKnowledgeAssembler().assemble(
                metricResult(Map.of(), merged, List.of(1L, 2L, 3L), tokensAll, 0, List.of()),
                KnowledgeOmissionState.empty());
        assertThat(normalOutcome.runtime().definitions()).containsOnlyKeys(1L, 2L, 3L);
        assertThat(normalOutcome.omissionState().isEmpty()).isTrue();

        // 最后一条进入宽限后停止，后续候选不再加入
        int normal = metricTokens(subMap(merged, 1L), Set.of(1L), List.of());
        int tokensABWithHint = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN,
                subMap(merged, 1L, 2L), Set.of(), Map.of(), 1_000_000, 0, List.of(), Set.of(1L, 2L), false,
                null, null, List.of(new com.qiheng.erp.ai.capability.knowledge.common.model.KnowledgeOmissionHint(
                        3L, "指标丙", 1, false))).tokens();
        var overflowOutcome = new MetricKnowledgeAssembler().assemble(
                metricResult(Map.of(), merged, List.of(1L, 2L, 3L), normal, tokensABWithHint - normal + 5,
                        List.of()), KnowledgeOmissionState.empty());
        // 提示与正文合计预算核算：第 1 条已占满正常预算，剩余候选转为补读提示而不是把未渲染正文留在 Map。
        assertThat(overflowOutcome.runtime().definitions()).containsOnlyKeys(1L);
        assertThat(overflowOutcome.runtime().rendered().includedIds()).containsExactly(1L);
        assertThat(overflowOutcome.runtime().rendered().text()).contains("ID 2：指标乙", "ID 3：指标丙");
        assertThat(overflowOutcome.runtime().rendered().overflowUsed()).isTrue();
        assertThat(overflowOutcome.omissionState().version(KnowledgeOmissionState.METRIC, 2L).orElse(-1))
                .isEqualTo(1);
        assertThat(overflowOutcome.omissionState().version(KnowledgeOmissionState.METRIC, 3L).orElse(-1))
                .isEqualTo(1);

        // 第一个候选超出硬上限被跳过，继续尝试后面更短的候选
        MetricDefinition large = new MetricDefinition(9, "超大指标甲", "很长的定义".repeat(40), "公式".repeat(30),
                List.of(), List.of("说明".repeat(30)), "元", "warehouse", 1, 1);
        Map<Long, MetricDefinition> mixed = new LinkedHashMap<>();
        mixed.put(9L, large);
        mixed.put(10L, metric(10, "短指标", 1));
        int shortTokens = metricTokens(subMap(mixed, 10L), Set.of(10L), List.of());
        var skipOutcome = new MetricKnowledgeAssembler().assemble(
                metricResult(Map.of(), mixed, List.of(9L, 10L), shortTokens, 120, List.of()),
                KnowledgeOmissionState.empty());
        assertThat(skipOutcome.runtime().definitions()).containsOnlyKeys(10L);
        assertThat(skipOutcome.runtime().rendered().text()).contains("ID 9：超大指标甲");
        assertThat(skipOutcome.omissionState().version(KnowledgeOmissionState.METRIC, 9L).orElse(-1))
                .isEqualTo(1);
    }

    @Test
    void metricOmissionPromptIsLazyPerVersionAndClearedWhenAdmittedLater() {
        MetricDefinition a = metric(1, "指标甲", 1);
        MetricDefinition b = new MetricDefinition(2, "指标乙", "很长的定义".repeat(20), "公式".repeat(20),
                List.of(), List.of("说明".repeat(10)), "元", "warehouse", 1, 1);
        Map<Long, MetricDefinition> merged = new LinkedHashMap<>();
        merged.put(1L, a);
        merged.put(2L, b);
        int normal = metricTokens(subMap(merged, 1L), Set.of(1L), List.of());
        int withHint = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, subMap(merged, 1L),
                Set.of(), Map.of(), 1_000_000, 0, List.of(), Set.of(1L), false, null, null,
                List.of(new com.qiheng.erp.ai.capability.knowledge.common.model.KnowledgeOmissionHint(
                        2L, "指标乙", 1, false))).tokens();
        int overflow = withHint - normal + 2;
        assertThat(normal + overflow).isLessThan(metricTokens(subMap(merged, 1L, 2L), Set.of(1L, 2L), List.of()));
        var assembler = new MetricKnowledgeAssembler();
        var first = assembler.assemble(metricResult(Map.of(), merged, List.of(1L, 2L), normal, overflow, List.of()),
                KnowledgeOmissionState.empty());
        assertThat(first.runtime().rendered().text()).contains("ID 2：指标乙");
        int nextVersion = first.omissionState().version(KnowledgeOmissionState.METRIC, 2L).orElseThrow();
        assertThat(nextVersion).isEqualTo(1);

        // 同版本再次命中：静默跳过，不重复提示也不改记录
        var second = assembler.assemble(metricResult(Map.of(), merged, List.of(1L, 2L), normal, overflow,
                List.of()), first.omissionState());
        assertThat(second.runtime().rendered().text()).doesNotContain("ID 2：指标乙");
        assertThat(second.omissionState().version(KnowledgeOmissionState.METRIC, 2L).orElse(-1)).isEqualTo(1);

        // 新版本再次命中：重新提示并懒更新版本号
        MetricDefinition b2 = new MetricDefinition(2, "指标乙", "很长的定义".repeat(20), "公式".repeat(20),
                List.of(), List.of("说明".repeat(10)), "元", "warehouse", 1, 2);
        Map<Long, MetricDefinition> merged2 = new LinkedHashMap<>();
        merged2.put(1L, a);
        merged2.put(2L, b2);
        int normal2 = metricTokens(subMap(merged2, 1L), Set.of(1L), List.of());
        int withHint2 = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, subMap(merged2, 1L),
                Set.of(), Map.of(), 1_000_000, 0, List.of(), Set.of(1L), false, null, null,
                List.of(new com.qiheng.erp.ai.capability.knowledge.common.model.KnowledgeOmissionHint(
                        2L, "指标乙", 2, false))).tokens();
        var third = assembler.assemble(metricResult(Map.of(), merged2, List.of(1L, 2L), normal2,
                withHint2 - normal2 + 2, List.of()), second.omissionState());
        assertThat(third.runtime().rendered().text()).contains("ID 2：指标乙");
        assertThat(third.omissionState().version(KnowledgeOmissionState.METRIC, 2L).orElse(-1)).isEqualTo(2);

        // 预算充足后正式进入 Map 并删除省略记录
        int enough = metricTokens(merged2, Set.of(1L, 2L), List.of());
        var fourth = assembler.assemble(metricResult(Map.of(), merged2, List.of(1L, 2L), enough, 0, List.of()),
                third.omissionState());
        assertThat(fourth.runtime().definitions()).containsOnlyKeys(1L, 2L);
        assertThat(fourth.omissionState().version(KnowledgeOmissionState.METRIC, 2L)).isEmpty();
    }

    @Test
    void metricStateReplaceFalseKeepsOmissionStateUnchanged() {
        MetricDefinition a = metric(1, "指标甲", 1);
        var state = KnowledgeOmissionState.empty().withPrompted(KnowledgeOmissionState.METRIC, 7L, 3);
        MetricTurnResult unavailable = new MetricTurnResult(Map.of(), Map.of(), Set.of(), Set.of(),
                List.of("暂时无法核实会话中的指标定义，本轮未使用历史指标。"), false,
                AuthorizedSchemaSnapshot.empty(), 512, 0, false, null, null);
        var outcome = new MetricKnowledgeAssembler().assemble(unavailable, state);
        assertThat(outcome.runtime().stateReplace()).isFalse();
        assertThat(outcome.omissionState().version(KnowledgeOmissionState.METRIC, 7L).orElse(-1)).isEqualTo(3);
        assertThat(outcome.runtime().rendered().text()).contains("暂时无法核实");
    }

    @Test
    void metricRefreshedExistingRecomputesBudgetVersionDedupRestoreAndRelease() {
        MetricDefinition hugeV2 = new MetricDefinition(1L, "刷新后指标", "说明".repeat(80), "公式".repeat(80),
                List.of(), List.of("要求".repeat(80)), "元", "warehouse", 1, 2);
        var assembler = new MetricKnowledgeAssembler();
        var first = assembler.assemble(metricResult(Map.of(1L, hugeV2), Map.of(1L, hugeV2), List.of(), 300, 0,
                List.of()), KnowledgeOmissionState.empty());
        assertThat(first.runtime().definitions()).isEmpty();
        assertThat(first.runtime().stateReplace()).isTrue();
        assertThat(first.runtime().omittedHints()).extracting(h -> h.id()).containsExactly(1L);
        assertThat(first.omissionState().version(KnowledgeOmissionState.METRIC, 1L)).hasValue(2);

        // 同版本再次命中不重复提示也不改记录；新版本重新提示并懒更新
        var repeat = assembler.assemble(metricResult(Map.of(1L, hugeV2), Map.of(1L, hugeV2), List.of(), 300, 0,
                List.of()), first.omissionState());
        assertThat(repeat.runtime().omittedHints()).isEmpty();
        assertThat(repeat.omissionState().version(KnowledgeOmissionState.METRIC, 1L)).hasValue(2);
        MetricDefinition hugeV3 = new MetricDefinition(1L, "刷新后指标", hugeV2.description(), hugeV2.formula(),
                List.of(), hugeV2.requirements(), "元", "warehouse", 1, 3);
        var upgraded = assembler.assemble(metricResult(Map.of(1L, hugeV3), Map.of(1L, hugeV3), List.of(), 300, 0,
                List.of()), repeat.omissionState());
        assertThat(upgraded.runtime().omittedHints()).singleElement()
                .satisfies(h -> assertThat(h.updated()).isTrue());
        assertThat(upgraded.omissionState().version(KnowledgeOmissionState.METRIC, 1L)).hasValue(3);

        // 跨轮恢复复核同样裁剪超限刷新知识并返回新省略状态
        var restored = assembler.revalidate(metricResult(Map.of(1L, hugeV3), Map.of(1L, hugeV3), List.of(), 300, 0,
                List.of()), KnowledgeOmissionState.empty());
        assertThat(restored.runtime().definitions()).isEmpty();
        assertThat(restored.omissionState().version(KnowledgeOmissionState.METRIC, 1L)).hasValue(3);

        // 预算释放后重新准入并清理省略记录
        int enough = metricTokens(Map.of(1L, hugeV3), Set.of(1L), List.of());
        var released = assembler.assemble(metricResult(Map.of(1L, hugeV3), Map.of(1L, hugeV3), List.of(1L),
                enough, 0, List.of()), upgraded.omissionState());
        assertThat(released.runtime().definitions()).containsOnlyKeys(1L);
        assertThat(released.runtime().definitions().get(1L).version()).isEqualTo(3);
        assertThat(released.omissionState().version(KnowledgeOmissionState.METRIC, 1L)).isEmpty();
    }

    @Test
    void domainRefreshedExistingParentUpgradeSingleOversizeRestoreAndRelease() {
        DomainKnowledgeBlock hugeExisting = domainBlock(501, 0, true, 2, "刷新正文".repeat(300));
        var assembler = new DomainKnowledgeAssembler();
        var trimmed = assembler.assemble(domainResult(Map.of(501L, hugeExisting), Map.of(501L, hugeExisting),
                Set.of(), Set.of(), Map.of(), 80, 0, List.of()), KnowledgeOmissionState.empty());
        assertThat(trimmed.runtime().blocks()).isEmpty();
        assertThat(trimmed.runtime().promptOmitted()).extracting(h -> h.id()).containsExactly(501L);
        assertThat(trimmed.omissionState().version(KnowledgeOmissionState.DOMAIN, 501L)).hasValue(2);

        // 恢复复核同样裁剪，预算释放后重新准入并清理记录
        var restored = assembler.revalidate(domainResult(Map.of(501L, hugeExisting), Map.of(501L, hugeExisting),
                Set.of(), Set.of(), Map.of(), 80, 0, List.of()), KnowledgeOmissionState.empty());
        assertThat(restored.runtime().blocks()).isEmpty();
        assertThat(restored.omissionState().version(KnowledgeOmissionState.DOMAIN, 501L)).hasValue(2);
        int enough = domainTokens(List.of(hugeExisting), 1_000_000, 0, List.of());
        var released = assembler.assemble(domainResult(Map.of(501L, hugeExisting), Map.of(501L, hugeExisting),
                Set.of(), Set.of(), Map.of(), enough, 0, List.of()), trimmed.omissionState());
        assertThat(released.runtime().blocks()).containsOnlyKeys(501L);
        assertThat(released.omissionState().version(KnowledgeOmissionState.DOMAIN, 501L)).isEmpty();

        // 父块升级后预算不足：删除新父块并回退保留原子块，父块提示与可信引用可见
        DomainKnowledgeBlock child1 = domainBlock(601, 202, true, 1, "子块601原文");
        DomainKnowledgeBlock child2 = domainBlock(602, 202, true, 1, "子块602原文");
        DomainKnowledgeBlock parent = domainBlock(202, 0, false, 1, "父块202正文".repeat(200));
        Map<Long, DomainKnowledgeBlock> existing = new LinkedHashMap<>();
        existing.put(601L, child1);
        existing.put(602L, child2);
        Map<Long, DomainKnowledgeBlock> merged = new LinkedHashMap<>(existing);
        merged.put(202L, parent);
        int childrenWithHint = domainTokens(List.of(child1, child2), 1_000_000, 0,
                List.of(new com.qiheng.erp.ai.capability.knowledge.common.model.KnowledgeOmissionHint(
                        202L, "标题202", 1, false))) + 5;
        var fallback = assembler.assemble(domainResult(existing, merged, Set.of(), Set.of(202L),
                Map.of(601L, 202L, 602L, 202L), childrenWithHint, 0, List.of()), KnowledgeOmissionState.empty());
        assertThat(fallback.runtime().blocks()).containsOnlyKeys(601L, 602L);
        assertThat(fallback.runtime().upgradedIds()).isEmpty();
        assertThat(fallback.runtime().promptOmitted()).extracting(h -> h.id()).contains(202L);
        assertThat(fallback.runtime().references()).containsKey(202L);
        assertThat(fallback.omissionState().version(KnowledgeOmissionState.DOMAIN, 202L)).hasValue(1);

        // 极小预算连提示也放不下时，不将未展示 ID 记为已提示
        DomainKnowledgeBlock tiny = domainBlock(701, 0, true, 1, "正文".repeat(100));
        var noRoom = assembler.assemble(domainResult(Map.of(701L, tiny), Map.of(701L, tiny), Set.of(), Set.of(),
                Map.of(), 1, 0, List.of()), KnowledgeOmissionState.empty());
        assertThat(noRoom.runtime().blocks()).isEmpty();
        assertThat(noRoom.omissionState().version(KnowledgeOmissionState.DOMAIN, 701L)).isEmpty();
    }

    private DomainKnowledgeBlock domainBlock(long id, long parentId, boolean searchable, int version,
                                             String content) {
        return new DomainKnowledgeBlock(id, 10, version, parentId == 0 ? null : parentId, "标题" + id,
                "文档 > 标题" + id, content, "hash-" + id + "-" + version, 100, (int) id, searchable);
    }

    private DomainTurnResult domainResult(Map<Long, DomainKnowledgeBlock> existing,
                                          Map<Long, DomainKnowledgeBlock> merged, Set<Long> added,
                                          Set<Long> upgraded, Map<Long, Long> childToParent,
                                          int normal, int overflow, List<Long> invalid) {
        return new DomainTurnResult(existing, merged, added, upgraded, Set.of(), Map.of(), invalid,
                childToParent, List.of(), true, normal, overflow, null);
    }

    private int domainTokens(List<DomainKnowledgeBlock> blocks, int normal, int overflow,
                             List<com.qiheng.erp.ai.capability.knowledge.common.model.KnowledgeOmissionHint> hints) {
        return DomainKnowledgeRenderer.render(blocks, normal, overflow, -1, List.of(), hints).tokens();
    }

    @Test
    void domainParentUpgradeAdmittedOnlyWhenBudgetFitsOtherwiseKeepsChildren() {
        DomainKnowledgeBlock child1 = domainBlock(401, 202, true, 1, "子块401正文");
        DomainKnowledgeBlock child2 = domainBlock(402, 202, true, 1, "子块402正文");
        DomainKnowledgeBlock parent = domainBlock(202, 0, false, 1, "父块202完整正文".repeat(80));
        Map<Long, DomainKnowledgeBlock> existing = new LinkedHashMap<>();
        existing.put(401L, child1);
        existing.put(402L, child2);
        Map<Long, DomainKnowledgeBlock> merged = new LinkedHashMap<>();
        merged.put(202L, parent);
        merged.put(401L, child1);
        merged.put(402L, child2);
        Map<Long, Long> mapping = Map.of(401L, 202L, 402L, 202L);

        // 预算充足：升级为完整父块并替换子块
        var fit = new DomainKnowledgeAssembler().assemble(domainResult(existing, merged, Set.of(), Set.of(202L),
                mapping, 100000, 0, List.of()), KnowledgeOmissionState.empty());
        assertThat(fit.runtime().blocks()).containsOnlyKeys(202L);
        assertThat(fit.runtime().rendered().text()).contains("父块202完整正文");
        assertThat(fit.runtime().upgradedIds()).containsExactly(202L);

        // 预算不足：保留原子块，父块给出补读提示与可信引用
        int childrenWithHint = domainTokens(List.of(child1, child2), 100000, 0,
                List.of(new com.qiheng.erp.ai.capability.knowledge.common.model.KnowledgeOmissionHint(
                        202L, "标题202", 1, false))) + 5;
        var fail = new DomainKnowledgeAssembler().assemble(domainResult(existing, merged, Set.of(), Set.of(202L),
                mapping, childrenWithHint, 0, List.of()), KnowledgeOmissionState.empty());
        assertThat(fail.runtime().blocks()).containsOnlyKeys(401L, 402L);
        assertThat(fail.runtime().rendered().text()).contains("202 标题202");
        assertThat(fail.runtime().references()).containsKey(202L);
        assertThat(fail.runtime().references().get(202L).version()).isEqualTo(1);
        assertThat(fail.omissionState().version(KnowledgeOmissionState.DOMAIN, 202L).orElse(-1)).isEqualTo(1);
    }

    @Test
    void domainAdmissionClearsAcceptedAndInvalidRecords() {
        DomainKnowledgeBlock existing = domainBlock(201, 0, true, 1, "已有正文");
        DomainKnowledgeBlock added = domainBlock(301, 0, true, 2, "新增正文");
        var state = KnowledgeOmissionState.empty()
                .withPrompted(KnowledgeOmissionState.DOMAIN, 301L, 1)
                .withPrompted(KnowledgeOmissionState.DOMAIN, 999L, 4);
        Map<Long, DomainKnowledgeBlock> merged = new LinkedHashMap<>();
        merged.put(301L, added);
        merged.put(201L, existing);
        var outcome = new DomainKnowledgeAssembler().assemble(domainResult(Map.of(201L, existing), merged,
                Set.of(301L), Set.of(), Map.of(), 100000, 0, List.of(999L)), state);
        assertThat(outcome.runtime().blocks()).containsOnlyKeys(301L, 201L);
        assertThat(outcome.omissionState().version(KnowledgeOmissionState.DOMAIN, 301L)).isEmpty();
        assertThat(outcome.omissionState().version(KnowledgeOmissionState.DOMAIN, 999L)).isEmpty();
    }

    @Test
    void omissionStateReadsLegacyStringKeysAndHookWritesRawMap() {
        Map<String, Object> raw = new LinkedHashMap<>();
        raw.put("METRIC", Map.of("1001", 2));
        raw.put("DOMAIN", Map.of("2001", "1"));
        KnowledgeOmissionState state = KnowledgeOmissionState.read(raw);
        assertThat(state.version(KnowledgeOmissionState.METRIC, 1001L).orElse(-1)).isEqualTo(2);
        assertThat(state.version(KnowledgeOmissionState.DOMAIN, 2001L).orElse(-1)).isEqualTo(1);

        var config = com.alibaba.cloud.ai.graph.RunnableConfig.builder().threadId("t1")
                .addMetadata(KnowledgeOmissionState.METADATA_KEY, state).build();
        var update = new KnowledgeOmissionStateHook()
                .beforeAgent(new com.alibaba.cloud.ai.graph.OverAllState(Map.of()), config).join();
        assertThat(update).containsKey(KnowledgeOmissionState.STATE_KEY);
        assertThat(KnowledgeOmissionState.read(update.get(KnowledgeOmissionState.STATE_KEY))
                .version(KnowledgeOmissionState.METRIC, 1001L).orElse(-1)).isEqualTo(2);
        // 复核失败/降级后与 Checkpoint 内容一致时不重复写状态，避免推进 Checkpoint 版本
        var unchangedState = new com.alibaba.cloud.ai.graph.OverAllState(
                Map.of(KnowledgeOmissionState.STATE_KEY, state.asStateMap()));
        assertThat(new KnowledgeOmissionStateHook().beforeAgent(unchangedState, config).join()).isEmpty();
        // 真实 Redis/JSON 反序列化后内层 key 为字符串，也必须识别为内容未变化
        var legacyStringKeys = new com.alibaba.cloud.ai.graph.OverAllState(Map.of(
                KnowledgeOmissionState.STATE_KEY, Map.of(
                        KnowledgeOmissionState.METRIC, Map.of("1001", 2),
                        KnowledgeOmissionState.DOMAIN, Map.of("2001", 1))));
        assertThat(new KnowledgeOmissionStateHook().beforeAgent(legacyStringKeys, config).join()).isEmpty();
    }
}
