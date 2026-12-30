package com.qiheng.erp.ai.capability.knowledge.process;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.common.model.ConversationTurn;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProcessKnowledgeServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AiProcessKnowledgeProperties PROPERTIES = new AiProcessKnowledgeProperties(true,
            "ai_process_knowledge", null, null, null, null, null,
            new AiProcessKnowledgeProperties.Context(10000, 2000, 6000), null);

    private final AiProcessKnowledgeMapper mapper = mock(AiProcessKnowledgeMapper.class);
    private final ProcessQueryRewriter rewriter = mock(ProcessQueryRewriter.class);
    private final ProcessRetrievalService retrievalService = mock(ProcessRetrievalService.class);
    private final ProcessKnowledgeService service = new ProcessKnowledgeService(PROPERTIES, mapper, rewriter,
            retrievalService, MAPPER);

    private static AiProcessKnowledge row(long id, String type, String name, int version, int status) {
        return new AiProcessKnowledge().setId(id).setKnowledgeType(type).setProcessCode("PURCHASE_ORDER")
                .setOperationCode("OPERATION".equals(type) ? "CANCEL" : "")
                .setName(name).setAliases(List.of(name + "别名"))
                .setDescription(name + "说明").setContent("# " + name).setVersion(version).setStatus(status);
    }

    private static ProcessQueryDecision retrieveDecision() {
        return ProcessQueryDecision.retrieve("取消采购订单", List.of("采购订单"), List.of("取消采购订单"),
                false, null, "qwen3.5:2b-erp-10k", 1, 0);
    }

    private static ProcessRetrievalTrace trace(ProcessQueryDecision decision, List<Long> passedIds,
                                               List<Long> rehitIds, boolean unavailable) {
        return new ProcessRetrievalTrace("user_turn", "取消采购订单", decision.rewrittenQuery(), true,
                false, null, 0, decision.processNames(), decision.operationNames(), List.of(), List.of(),
                rehitIds, passedIds, unavailable ? List.of("不可用") : List.of(), 1, 2, unavailable);
    }

    @Test
    void skipsRetrievalWhenDecisionSaysNoAndRevalidatesExistingContext() {
        when(mapper.selectAnyByIds(anyCollection())).thenReturn(List.of(row(1, "PROCESS", "采购订单", 3, 1)));
        var decision = ProcessQueryDecision.noRetrieval("qwen3.5:2b-erp-10k", 5, 0);
        when(rewriter.rewrite(eq("查昨天销售额"), anyList(), anyBoolean(), any())).thenReturn(decision);
        var skipped = new ProcessRetrievalResult(List.of(), List.of(), List.of(), false,
                trace(decision, List.of(), List.of(), false));
        when(retrievalService.retrieve(eq(decision), eq("查昨天销售额"), anyString(), any(), any())).thenReturn(skipped);

        Map<Long, ProcessKnowledge> stale = Map.of(1L, new ProcessKnowledge(1L, "PROCESS", "PURCHASE_ORDER", "",
                "旧采购订单", List.of(), "旧说明", "旧正文", 1, 1));
        var result = service.prepareTurn("查昨天销售额", List.of(new ConversationTurn("旧问", "旧答")), stale,
                "user_turn", false);

        assertThat(result.processContext()).containsOnlyKeys(1L);
        assertThat(result.processContext().get(1L).version()).isEqualTo(3);
        assertThat(result.processContext().get(1L).name()).isEqualTo("采购订单");
        assertThat(result.addedIds()).isEmpty();
        assertThat(result.notices()).isEmpty();
        assertThat(result.stateReplace()).isTrue();
        assertThat(result.maxTokens()).isEqualTo(10000);
        assertThat(result.overflowTokens()).isEqualTo(2000);
    }

    @Test
    void mergesNewPassedBeforeExistingAndReportsInvalidAndRehit() {
        when(mapper.selectAnyByIds(anyCollection())).thenReturn(List.of(
                row(1, "PROCESS", "采购订单", 2, 1),
                row(2, "OPERATION", "取消采购订单", 1, 1)));
        var decision = retrieveDecision();
        when(rewriter.rewrite(eq("取消采购订单"), anyList(), anyBoolean(), any())).thenReturn(decision);
        var candidate1 = new ProcessRetrievedCandidate(1, "PROCESS", "采购订单", List.of(), "说明", 2, 0.9,
                List.of(), true, null, 10.0);
        var candidate2 = new ProcessRetrievedCandidate(2, "OPERATION", "取消采购订单", List.of(), "说明", 1, 0.8,
                List.of(), false, 0.7, null);
        var candidate3 = new ProcessRetrievedCandidate(3, "OPERATION", "已改版操作", List.of(), "说明", 1, 0.7,
                List.of(), false, 0.7, null);
        var retrieval = new ProcessRetrievalResult(List.of(candidate1, candidate2, candidate3), List.of(9L),
                List.of(), false, trace(decision, List.of(1L, 2L, 3L), List.of(9L), false));
        when(retrievalService.retrieve(eq(decision), eq("取消采购订单"), anyString(), any(), any()))
                .thenReturn(retrieval);

        Map<Long, ProcessKnowledge> existing = new LinkedHashMap<>();
        existing.put(1L, new ProcessKnowledge(1L, "PROCESS", "PURCHASE_ORDER", "", "采购订单", List.of(),
                "说明", "旧正文", 2, 1));
        var result = service.prepareTurn("取消采购订单", List.of(), existing, "user_turn", false);

        assertThat(result.addedIds()).containsExactly(2L);
        assertThat(result.invalidIds()).containsExactly(3L);
        assertThat(result.processContext()).containsOnlyKeys(1L, 2L);
        assertThat(result.processContext().get(1L).content()).isEqualTo("# 采购订单");
        assertThat(result.processContext().get(2L).content()).isEqualTo("# 取消采购订单");
        assertThat(result.notices()).isEmpty();
        assertThat(result.trace().addedIds()).containsExactly(2L);
        assertThat(result.trace().rehitIds()).containsExactly(9L);
        assertThat(result.trace().invalidIds()).containsExactly(3L);
        assertThat(result.trace().warnings()).anyMatch(w -> w.contains("MySQL"));
    }

    @Test
    void returnsNoNewNoticeWhenAllCandidatesInvalidOrRehit() {
        when(mapper.selectAnyByIds(anyCollection())).thenReturn(List.of());
        var decision = retrieveDecision();
        when(rewriter.rewrite(eq("取消采购订单"), anyList(), anyBoolean(), any())).thenReturn(decision);
        var retrieval = new ProcessRetrievalResult(
                List.of(new ProcessRetrievedCandidate(3, "OPERATION", "已改版操作", List.of(), "说明", 1, 0.7,
                        List.of(), false, 0.7, null)),
                List.of(), List.of(), false, trace(decision, List.of(3L), List.of(), false));
        when(retrievalService.retrieve(eq(decision), eq("取消采购订单"), anyString(), any(), any()))
                .thenReturn(retrieval);
        var result = service.prepareTurn("取消采购订单", List.of(), Map.of(), "user_turn", false);
        assertThat(result.addedIds()).isEmpty();
        assertThat(result.invalidIds()).containsExactly(3L);
        assertThat(result.notices()).containsExactly("本轮未新增操作流程知识。");
    }

    @Test
    void unavailableSearchOrMapperReportsDegradedNoticeWithStateReplace() {
        var decision = retrieveDecision();
        when(rewriter.rewrite(eq("取消采购订单"), anyList(), anyBoolean(), any())).thenReturn(decision);
        var retrieval = new ProcessRetrievalResult(List.of(), List.of(), List.of("操作流程知识检索服务暂不可用"),
                true, trace(decision, List.of(), List.of(), true));
        when(retrievalService.retrieve(eq(decision), eq("取消采购订单"), anyString(), any(), any())).thenReturn(retrieval);
        var unavailable = service.prepareTurn("取消采购订单", List.of(), Map.of(), "user_turn", false);
        assertThat(unavailable.notices()).anyMatch(n -> n.contains("暂不可用"));
        assertThat(unavailable.processContext()).isEmpty();

        when(mapper.selectAnyByIds(anyCollection())).thenThrow(new IllegalStateException("db down"));
        var dbDown = service.prepareTurn("取消采购订单", List.of(), Map.of(1L,
                new ProcessKnowledge(1L, "PROCESS", "PURCHASE_ORDER", "", "采购订单", List.of(), "x", "x", 1, 1)),
                "user_turn", false);
        assertThat(dbDown.notices()).anyMatch(n -> n.contains("无法核实会话"));
        assertThat(dbDown.stateReplace()).isFalse();
        assertThat(dbDown.processContext()).isEmpty();
    }

    @Test
    void revalidateOnlyNeverCallsRewriterOrRetrievalAndFiltersDisabledRows() {
        when(mapper.selectAnyByIds(anyCollection())).thenReturn(List.of(
                row(1, "PROCESS", "采购订单", 4, 0),
                row(2, "OPERATION", "取消采购订单", 5, 1)));
        var result = service.revalidateOnly(Map.of(
                1L, new ProcessKnowledge(1L, "PROCESS", "PURCHASE_ORDER", "", "采购订单", List.of(), "x", "x", 1, 1),
                2L, new ProcessKnowledge(2L, "OPERATION", "PURCHASE_ORDER", "CANCEL", "取消采购订单", List.of(),
                        "旧说明", "旧正文", 1, 1)));
        assertThat(result.processContext()).containsOnlyKeys(2L);
        assertThat(result.processContext().get(2L).version()).isEqualTo(5);
        assertThat(result.stateReplace()).isTrue();
        verify(rewriter, never()).rewrite(anyString(), anyList(), anyBoolean(), any());
        verify(retrievalService, never()).retrieve(any(), anyString(), anyString(), any(), any());
    }

    @Test
    void overallPrepareBudgetCancelsSlowRewriteAndDegradesWithoutReplacingState() throws Exception {
        var decision = retrieveDecision();
        CountDownLatch interrupted = new CountDownLatch(1);
        AtomicBoolean startedWorker = new AtomicBoolean();
        when(rewriter.rewrite(eq("取消采购订单"), anyList(), anyBoolean(), any())).thenAnswer(invocation -> {
            startedWorker.set(true);
            try {
                Thread.sleep(5000);
            } catch (InterruptedException error) {
                interrupted.countDown();
                Thread.currentThread().interrupt();
                throw new IllegalStateException("interrupted", error);
            }
            return decision;
        });
        long started = System.nanoTime();
        var result = service.prepareTurn("取消采购订单", List.of(), Map.of(1L,
                new ProcessKnowledge(1L, "PROCESS", "PURCHASE_ORDER", "", "采购订单", List.of(), "x", "x", 1, 1)),
                "user_turn", false, ProcessPrepareDeadline.start(80));
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(elapsedMs).isLessThan(1000);
        assertThat(result.stateReplace()).isFalse();
        assertThat(result.processContext()).isEmpty();
        assertThat(result.notices()).anyMatch(notice -> notice.contains("整体预算") || notice.contains("超时"));
        // cancel(true) 必须真正中断后台虚拟线程，而不是只取消 Future 状态
        assertThat(startedWorker).isTrue();
        assertThat(interrupted.await(2, TimeUnit.SECONDS)).isTrue();
        verify(retrievalService, never()).retrieve(any(), anyString(), anyString(), any(), any());
    }

    @Test
    void timeoutAfterRetrievalKeepsRevalidatedContextAndMergesRetrievalWarnings() {
        when(mapper.selectAnyByIds(anyCollection())).thenReturn(List.of(row(1, "PROCESS", "采购订单", 3, 1)));
        var decision = retrieveDecision();
        when(rewriter.rewrite(eq("取消采购订单"), anyList(), anyBoolean(), any())).thenReturn(decision);
        AtomicLong clock = new AtomicLong(0L);
        var trace = trace(decision, List.of(1L), List.of(), false);
        var retrieval = new ProcessRetrievalResult(List.of(), List.of(), List.of("单路检索降级"),
                false, trace);
        when(retrievalService.retrieve(eq(decision), eq("取消采购订单"), anyString(), any(), any()))
                .thenAnswer(invocation -> {
                    clock.addAndGet(10_000_000_000L);
                    return retrieval;
                });
        ProcessPrepareDeadline deadline = ProcessPrepareDeadline.start(5000, clock::get);
        Map<Long, ProcessKnowledge> stale = Map.of(1L, new ProcessKnowledge(1L, "PROCESS", "PURCHASE_ORDER", "",
                "旧采购订单", List.of(), "旧说明", "旧正文", 1, 1));

        var result = service.prepareTurn("取消采购订单", List.of(), stale, "user_turn", false, deadline);

        assertThat(result.stateReplace()).isFalse();
        assertThat(result.processContext()).containsOnlyKeys(1L);
        assertThat(result.processContext().get(1L).name()).isEqualTo("采购订单");
        assertThat(result.notices()).anyMatch(notice -> notice.contains("超时"));
        assertThat(result.trace().warnings()).contains("单路检索降级");
    }

    @Test
    void overallRecoveryBudgetDegradesWhenRevalidationExceedsDeadline() {
        when(mapper.selectAnyByIds(anyCollection())).thenAnswer(invocation -> {
            Thread.sleep(300);
            return List.of(row(1, "PROCESS", "采购订单", 2, 1));
        });
        long started = System.nanoTime();
        var result = service.revalidateOnly(Map.of(1L,
                new ProcessKnowledge(1L, "PROCESS", "PURCHASE_ORDER", "", "采购订单", List.of(), "x", "x", 1, 1)),
                ProcessPrepareDeadline.start(60));
        long elapsedMs = (System.nanoTime() - started) / 1_000_000;

        assertThat(elapsedMs).isLessThan(1000);
        assertThat(result.stateReplace()).isFalse();
        assertThat(result.processContext()).isEmpty();
        assertThat(result.notices()).anyMatch(notice -> notice.contains("整体预算") || notice.contains("超时"));
    }
}
