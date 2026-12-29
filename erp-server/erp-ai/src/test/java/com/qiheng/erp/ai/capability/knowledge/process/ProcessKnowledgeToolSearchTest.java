package com.qiheng.erp.ai.capability.knowledge.process;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProcessKnowledgeToolSearchTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AiProcessKnowledgeProperties PROPERTIES = new AiProcessKnowledgeProperties(true,
            "ai_process_knowledge", null, null, null, null, null, null, null);

    private final AiProcessKnowledgeMapper mapper = mock(AiProcessKnowledgeMapper.class);
    private final ProcessQueryRewriter rewriter = mock(ProcessQueryRewriter.class);
    private final ProcessRetrievalService retrievalService = mock(ProcessRetrievalService.class);
    private final ProcessKnowledgeService service = new ProcessKnowledgeService(PROPERTIES, mapper, rewriter,
            retrievalService, MAPPER);

    private static AiProcessKnowledge row(long id, String type, String name, int version, int status) {
        return new AiProcessKnowledge().setId(id).setKnowledgeType(type).setProcessCode("PURCHASE_ORDER")
                .setOperationCode("OPERATION".equals(type) ? "CANCEL" : "").setName(name).setAliases(List.of())
                .setDescription("说明").setContent("正文-" + name).setVersion(version).setStatus(status);
    }

    private static ProcessRetrievedCandidate candidate(long id, String type, int version) {
        return new ProcessRetrievedCandidate(id, type, "名称" + id, List.of(), "说明", version, 0.8, List.of(), true,
                null, null);
    }

    @Test
    void naturalLanguageSearchReturnsNewDocumentsAndClassifiesRehitAndInvalidRows() {
        var decision = ProcessQueryDecision.retrieve("取消采购订单", List.of("采购订单"), List.of("取消采购订单"),
                false, null, "m", 1, 0);
        when(rewriter.rewrite(eq("采购订单怎么取消"), anyList(), eq(true))).thenReturn(decision);
        var trace = new ProcessRetrievalTrace("tool", "采购订单怎么取消", "取消采购订单", true, false, null, 0,
                List.of("采购订单"), List.of("取消采购订单"), List.of(), List.of(), List.of(4L), List.of(1L, 2L, 3L),
                List.of(), 2, 3, false);
        var retrieval = new ProcessRetrievalResult(List.of(candidate(1, "PROCESS", 2),
                candidate(2, "OPERATION", 1), candidate(3, "OPERATION", 1)), List.of(4L), List.of(), false, trace);
        when(retrievalService.retrieve(eq(decision), eq("采购订单怎么取消"), eq("tool"), any())).thenReturn(retrieval);
        when(mapper.selectAnyByIds(anyCollection())).thenReturn(List.of(
                row(1, "PROCESS", "采购订单流程", 2, 1),
                row(2, "OPERATION", "取消采购订单", 1, 1),
                row(3, "OPERATION", "已改版操作", 2, 1),
                row(4, "OPERATION", "已展示操作", 1, 1)));

        var outcome = service.searchForTool("采购订单怎么取消", null, null, null, Map.of(1L, 2, 4L, 1));
        assertThat(outcome.error()).isNull();
        assertThat(outcome.documents()).extracting(ProcessKnowledge::id).containsExactly(2L, 3L);
        assertThat(outcome.documents().get(1).version()).isEqualTo(2);
        assertThat(outcome.rehitIds()).containsExactlyInAnyOrder(4L, 1L);
        assertThat(outcome.invalidIds()).isEmpty();
    }

    @Test
    void explicitNamesSkipRewriterAndQueryByIdsReadsDirectly() {
        when(retrievalService.retrieve(any(), eq("采购订单流程"), eq("tool"), any())).thenReturn(
                new ProcessRetrievalResult(List.of(), List.of(), List.of(), false,
                        new ProcessRetrievalTrace("tool", "采购订单流程", "采购订单流程", true, false, null, 0,
                                List.of("采购订单"), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                                1, 2, false)));
        service.searchForTool("采购订单流程", null, List.of("采购订单"), List.of(), Map.of());
        // 仅提供流程/操作名称（无 query）也能触发确定性检索
        when(retrievalService.retrieve(any(), eq("采购订单"), eq("tool"), any())).thenReturn(
                new ProcessRetrievalResult(List.of(), List.of(), List.of(), false,
                        new ProcessRetrievalTrace("tool", "采购订单", "采购订单", true, false, null, 0,
                                List.of("采购订单"), List.of(), List.of(), List.of(), List.of(), List.of(), List.of(),
                                1, 2, false)));
        var namesOnly = service.searchForTool(null, null, List.of("采购订单"), null, Map.of());
        assertThat(namesOnly.error()).isNull();
        verify(rewriter, never()).rewrite(any(), anyList(), eq(true));

        when(mapper.selectAnyByIds(anyCollection())).thenReturn(List.of(
                row(1, "PROCESS", "采购订单流程", 2, 1),
                row(2, "OPERATION", "取消采购订单", 1, 0)));
        var ids = service.searchForTool(null, List.of(1L, 2L, 3L), null, null, Map.of(1L, 2));
        assertThat(ids.documents()).isEmpty();
        assertThat(ids.rehitIds()).containsExactly(1L);
        assertThat(ids.invalidIds()).containsExactly(2L, 3L);
    }

    @Test
    void unavailableRetrievalAndMapperFailureReturnErrorOutcome() {
        var decision = ProcessQueryDecision.retrieve("采购订单", List.of(), List.of(), false, null, "m", 1, 0);
        when(rewriter.rewrite(any(), anyList(), eq(true))).thenReturn(decision);
        when(retrievalService.retrieve(eq(decision), eq("采购订单"), eq("tool"), any())).thenReturn(
                new ProcessRetrievalResult(List.of(), List.of(), List.of("暂不可用"), true,
                        new ProcessRetrievalTrace("tool", "采购订单", "采购订单", true, false, null, 0, List.of(),
                                List.of(), List.of(), List.of(), List.of(), List.of(), List.of("暂不可用"),
                                1, 2, true)));
        var unavailable = service.searchForTool("采购订单", null, null, null, Map.of());
        assertThat(unavailable.error()).isNotBlank();
        assertThat(unavailable.documents()).isEmpty();

        var decision2 = ProcessQueryDecision.retrieve("采购订单", List.of(), List.of(), false, null, "m", 1, 0);
        when(rewriter.rewrite(eq("采购订单2"), anyList(), eq(true))).thenReturn(decision2);
        when(retrievalService.retrieve(eq(decision2), eq("采购订单2"), eq("tool"), any())).thenReturn(
                new ProcessRetrievalResult(List.of(candidate(1, "PROCESS", 1)), List.of(), List.of(), false,
                        new ProcessRetrievalTrace("tool", "采购订单2", "采购订单2", true, false, null, 0, List.of(),
                                List.of(), List.of(), List.of(), List.of(), List.of(1L), List.of(), 1, 2,
                                false)));
        when(mapper.selectAnyByIds(anyCollection())).thenThrow(new IllegalStateException("db down"));
        var dbDown = service.searchForTool("采购订单2", null, null, null, Map.of());
        assertThat(dbDown.error()).isNotBlank();
    }
}
