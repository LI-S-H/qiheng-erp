package com.qiheng.erp.ai.agent.main;

import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisSaver;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;
import com.qiheng.erp.ai.business.conversation.ConversationExecutionLock;
import com.qiheng.erp.ai.business.conversation.ConversationMessageStore;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessPrepareDeadline;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessQueryDecision;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessRetrievalTrace;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessTurnResult;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessTurnTrace;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiConversation;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiConversationMapper;
import com.qiheng.erp.ai.shared.agent.ConfirmationApplier;
import com.qiheng.erp.security.domain.dto.LoginUser;
import com.qiheng.erp.security.service.LoginUserService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RLock;
import org.redisson.misc.CompletableFutureWrapper;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MainAgentServiceProcessTest {

    private static ProcessKnowledge knowledge(long id, String name, String content) {
        return new ProcessKnowledge(id, "PROCESS", "PURCHASE_ORDER", "", name, List.of(), "说明", content, 1, 1);
    }

    private static ProcessTurnResult processTurn(Map<Long, ProcessKnowledge> existing,
                                                 Map<Long, ProcessKnowledge> context, Set<Long> added) {
        var decision = ProcessQueryDecision.retrieve("采购订单流程", List.of("采购订单"), List.of(), false, null,
                "qwen3.5:2b-erp-10k", 1, 0);
        var retrieval = new ProcessRetrievalTrace("user_turn", "采购订单流程", "采购订单流程", true, false, null,
                0, decision.processNames(), List.of(), List.of(), List.of(), List.of(),
                List.copyOf(added), List.of(), 2, 3, false);
        var trace = new ProcessTurnTrace("user_turn", decision, retrieval, List.copyOf(added), List.of(), List.of(),
                List.of(), 5, ProcessTurnTrace.StageTiming.EMPTY);
        return new ProcessTurnResult(existing, context, added, Set.of(), List.of(), true, 10000, 2000, trace);
    }

    private void prepareCommon(ReactAgent agent, ArgumentCaptor<RunnableConfig> configCaptor) throws Exception {
        var end = mock(NodeOutput.class);
        when(end.isEND()).thenReturn(true);
        when(end.state()).thenReturn(new OverAllState(Map.of()));
        when(agent.stream(anyString(), configCaptor.capture())).thenReturn(Flux.just(end));
        when(agent.stream(anyMap(), configCaptor.capture())).thenReturn(Flux.just(end));
    }

    private LoginUserService users(ConversationExecutionLock locks, RLock lock) {
        var users = mock(LoginUserService.class);
        var user = new LoginUser();
        user.setPermissionCodes(List.of("ai:assistant:use", "warehouse:query"));
        when(users.findByUserId(1L)).thenReturn(user);
        when(locks.of(101)).thenReturn(lock);
        when(lock.tryLockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>(true));
        when(lock.unlockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>((Void) null));
        return users;
    }

    @Test
    void newTurnPreparesProcessKnowledgeAndRecordsRetrievalAndInjectionTrace() throws Exception {
        var agent = mock(ReactAgent.class);
        ArgumentCaptor<RunnableConfig> configCaptor = ArgumentCaptor.forClass(RunnableConfig.class);
        prepareCommon(agent, configCaptor);
        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(101L, 1L)).thenReturn(new AiConversation());
        var locks = mock(ConversationExecutionLock.class);
        var lock = mock(RLock.class);
        var users = users(locks, lock);
        var saver = mock(RedisSaver.class);
        var existing = Map.of(3001L, knowledge(3001, "采购订单流程", "旧正文"));
        var checkpoint = Checkpoint.builder().id("cp-1").nodeId("node").nextNodeId("end")
                .state(Map.of(ProcessKnowledgeRuntime.STATE_KEY, existing)).build();
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        var traceMapper = mock(AiAgentTraceMapper.class);
        var processService = mock(ProcessKnowledgeService.class);
        var merged = Map.of(3001L, knowledge(3001, "采购订单流程", "旧正文"),
                3002L, knowledge(3002, "取消采购订单", "新流程正文"));
        when(processService.startDeadline()).thenReturn(ProcessPrepareDeadline.start(5000));
        when(processService.prepareTurn(eq("采购订单怎么取消"), anyList(), eq(existing), eq("user_turn"),
                eq(false), any())).thenReturn(processTurn(existing, merged, Set.of(3002L)));
        var service = new MainAgentService(agent, saver, conversations, users, locks,
                mock(ConversationMessageStore.class), new ObjectMapper(), traceMapper, null, null, null, null, null,
                processService);
        service.streamForUser(1, 101, "采购订单怎么取消").blockLast();

        ProcessKnowledgeRuntime used = (ProcessKnowledgeRuntime)
                configCaptor.getValue().metadata(ProcessKnowledgeRuntime.METADATA_KEY).orElseThrow();
        assertThat(used.rendered().text()).contains("【ERP 操作流程知识】", "一、采购订单流程", "二、取消采购订单",
                "新流程正文");
        assertThat(used.contextMap()).containsOnlyKeys(3001L, 3002L);
        assertThat(used.addedIds()).containsExactly(3002L);
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(traceMapper).insert(eq(1L), eq(101L), anyString(), eq("MAIN"), eq("PROCESS_RETRIEVAL"),
                content.capture());
        assertThat(content.getValue()).contains("\"trigger\":\"user_turn\"");
        ArgumentCaptor<String> injection = ArgumentCaptor.forClass(String.class);
        verify(traceMapper).insert(eq(1L), eq(101L), anyString(), eq("MAIN"), eq("PROCESS_INJECTION"),
                injection.capture());
        assertThat(injection.getValue()).contains("renderedIds").contains("3002");
    }

    @Test
    void processFailureDegradesWithoutBreakingRunAndKeepsOldState() throws Exception {
        var agent = mock(ReactAgent.class);
        ArgumentCaptor<RunnableConfig> configCaptor = ArgumentCaptor.forClass(RunnableConfig.class);
        prepareCommon(agent, configCaptor);
        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(101L, 1L)).thenReturn(new AiConversation());
        var locks = mock(ConversationExecutionLock.class);
        var lock = mock(RLock.class);
        var users = users(locks, lock);
        var saver = mock(RedisSaver.class);
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.empty());
        var traceMapper = mock(AiAgentTraceMapper.class);
        var processService = mock(ProcessKnowledgeService.class);
        when(processService.startDeadline()).thenReturn(ProcessPrepareDeadline.start(5000));
        when(processService.prepareTurn(anyString(), anyList(), any(), anyString(), anyBoolean(), any()))
                .thenThrow(new IllegalStateException("process boom"));
        var service = new MainAgentService(agent, saver, conversations, users, locks,
                mock(ConversationMessageStore.class), new ObjectMapper(), traceMapper, null, null, null, null, null,
                processService);
        service.streamForUser(1, 101, "采购订单怎么取消").blockLast();

        ProcessKnowledgeRuntime degraded = (ProcessKnowledgeRuntime)
                configCaptor.getValue().metadata(ProcessKnowledgeRuntime.METADATA_KEY).orElseThrow();
        assertThat(degraded.stateReplace()).isFalse();
        assertThat(degraded.rendered().text()).contains("暂时无法核实");
        verify(traceMapper, never()).insert(anyLong(), anyLong(), anyString(), eq("MAIN"),
                eq("PROCESS_RETRIEVAL"), anyString());
    }

    @Test
    void resumeAfterConfirmationRevalidatesProcessWithoutNewRetrieval() throws Exception {
        var agent = mock(ReactAgent.class);
        ArgumentCaptor<RunnableConfig> configCaptor = ArgumentCaptor.forClass(RunnableConfig.class);
        prepareCommon(agent, configCaptor);
        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(101L, 1L)).thenReturn(new AiConversation());
        var locks = mock(ConversationExecutionLock.class);
        var lock = mock(RLock.class);
        var users = users(locks, lock);
        var existing = Map.of(3001L, knowledge(3001, "采购订单流程", "已有流程正文"));
        var checkpoint = Checkpoint.builder().id("cp-1").nodeId("node").nextNodeId("end")
                .state(Map.of(ProcessKnowledgeRuntime.STATE_KEY, existing)).build();
        var saver = mock(RedisSaver.class);
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        var traceMapper = mock(AiAgentTraceMapper.class);
        var processService = mock(ProcessKnowledgeService.class);
        var revalidated = new ProcessTurnResult(existing, existing, Set.of(), Set.of(), List.of(), true, 10000,
                2000, null);
        when(processService.startDeadline()).thenReturn(ProcessPrepareDeadline.start(5000));
        when(processService.revalidateOnly(eq(existing), any())).thenReturn(revalidated);
        var service = new MainAgentService(agent, saver, conversations, users, locks,
                mock(ConversationMessageStore.class), new ObjectMapper(), traceMapper, null, null, null, null, null,
                processService);
        service.resumeAfterConfirmation(1L, 101L, "run-1", mock(ConfirmationApplier.class)).blockLast();

        verify(processService).revalidateOnly(eq(existing), any());
        verify(processService, never()).prepareTurn(anyString(), anyList(), any(), anyString(), anyBoolean(),
                any());
        ProcessKnowledgeRuntime runtime = (ProcessKnowledgeRuntime)
                configCaptor.getValue().metadata(ProcessKnowledgeRuntime.METADATA_KEY).orElseThrow();
        assertThat(runtime.rendered().text()).contains("已有流程正文");
        verify(traceMapper, never()).insert(anyLong(), anyLong(), anyString(), eq("MAIN"),
                eq("PROCESS_RETRIEVAL"), anyString());
    }
}
