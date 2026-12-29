package com.qiheng.erp.ai.agent.main;

import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisSaver;
import com.qiheng.erp.ai.shared.agent.ConfirmationApplier;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.runtime.AgentRunKeys;
import com.qiheng.erp.ai.business.conversation.ConversationExecutionLock;
import com.qiheng.erp.ai.business.conversation.ConversationMessageStore;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricDeadline;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricExtraction;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricRetrievalTrace;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricTurnResult;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiConversation;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiConversationMapper;
import com.qiheng.erp.security.domain.dto.LoginUser;
import com.qiheng.erp.security.service.LoginUserService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.redisson.api.RLock;
import org.redisson.misc.CompletableFutureWrapper;
import reactor.core.publisher.Flux;

import java.util.List;
import java.util.Set;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyMap;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class MainAgentServiceMetricTest {

    @Test
    void metricPermissionLookupHonorsDeadline() {
        var users = mock(LoginUserService.class);
        when(users.findByUserId(1L)).thenAnswer(invocation -> {
            Thread.sleep(2000);
            return new LoginUser();
        });
        long started = System.nanoTime();
        org.assertj.core.api.Assertions.assertThatThrownBy(() ->
                MainAgentService.metricPermissions(users, 1L, MetricDeadline.start(80)))
                .isInstanceOf(IllegalStateException.class);
        assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(800L);
    }

    @Test
    void passesTrustedMetricRuntimeToModelConfigAndRecordsRetrievalTrace() throws Exception {
        var agent = mock(ReactAgent.class);
        var end = mock(NodeOutput.class);
        when(end.isEND()).thenReturn(true);
        when(end.state()).thenReturn(new OverAllState(Map.of()));
        ArgumentCaptor<RunnableConfig> configCaptor = ArgumentCaptor.forClass(RunnableConfig.class);
        when(agent.stream(anyString(), configCaptor.capture())).thenReturn(Flux.just(end));

        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(101L, 1L)).thenReturn(new AiConversation());
        var users = mock(LoginUserService.class);
        var user = new LoginUser();
        user.setPermissionCodes(List.of("ai:assistant:use", "warehouse:query"));
        when(users.findByUserId(1L)).thenReturn(user);
        var locks = mock(ConversationExecutionLock.class);
        var lock = mock(RLock.class);
        when(locks.of(101)).thenReturn(lock);
        when(lock.tryLockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>(true));
        when(lock.unlockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>((Void) null));
        var saver = mock(RedisSaver.class);
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.empty());
        var traceMapper = mock(AiAgentTraceMapper.class);

        MetricDefinition definition = new MetricDefinition(1005L, "库存金额", "库存资金占用金额", "库存数量 × 参考采购价",
                List.of(), List.of("参考价为空不按0计"), "元", "warehouse", 1, 1);
        var runtime = new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_MAIN,
                Map.of(1005L, definition), null, 12000);
        var trace = new MetricRetrievalTrace("查询库存金额", MetricExtraction.EMPTY, false, 0,
                List.of(), List.of(), List.of(), 0.7, false, false, null, 0, 0, 1,
                List.of(1005L), List.of());
        var turn = new MetricTurnResult(Map.of(), Map.of(1005L, definition), Set.of(), Set.of(), List.of(), true,
                com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot.empty(), 12000, 0, false, null, trace);
        var metricService = mock(MetricKnowledgeService.class);
        when(metricService.startDeadline()).thenReturn(MetricDeadline.start(5000));
        when(metricService.prepareTurn(eq(1L), eq(101L), anyList(), eq("查询库存金额"), anyList(), any(),
                any(MetricDeadline.class))).thenReturn(turn);

        var service = new MainAgentService(agent, saver, conversations, users, locks,
                mock(ConversationMessageStore.class), new ObjectMapper(), traceMapper, null, null, null,
                metricService);
        service.streamForUser(1, 101, "查询库存金额").blockLast();

        verify(metricService).prepareTurn(eq(1L), eq(101L), anyList(), eq("查询库存金额"), anyList(), any(),
                any(MetricDeadline.class));
        RunnableConfig used = configCaptor.getValue();
        MetricKnowledgeRuntime usedRuntime = (MetricKnowledgeRuntime)
                used.metadata(MetricKnowledgeRuntime.METADATA_KEY).orElseThrow();
        assertThat(usedRuntime.rendered().text()).contains("库存金额");
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(traceMapper).insert(eq(1L), eq(101L), anyString(), eq("MAIN"), eq("METRIC_RETRIEVAL"),
                content.capture());
        assertThat(content.getValue()).contains("1005").contains("库存金额");
    }

    @Test
    void disabledMetricKnowledgeKeepsOriginalPathWithoutMetadataOrTrace() throws Exception {
        var agent = mock(ReactAgent.class);
        var end = mock(NodeOutput.class);
        when(end.isEND()).thenReturn(true);
        when(end.state()).thenReturn(new OverAllState(Map.of()));
        ArgumentCaptor<RunnableConfig> configCaptor = ArgumentCaptor.forClass(RunnableConfig.class);
        when(agent.stream(anyString(), configCaptor.capture())).thenReturn(Flux.just(end));
        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(101L, 1L)).thenReturn(new AiConversation());
        var users = mock(LoginUserService.class);
        var user = new LoginUser();
        user.setPermissionCodes(List.of("ai:assistant:use", "warehouse:query"));
        when(users.findByUserId(1L)).thenReturn(user);
        var locks = mock(ConversationExecutionLock.class);
        var lock = mock(RLock.class);
        when(locks.of(101)).thenReturn(lock);
        when(lock.tryLockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>(true));
        when(lock.unlockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>((Void) null));
        var saver = mock(RedisSaver.class);
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.empty());
        var traceMapper = mock(AiAgentTraceMapper.class);
        var service = new MainAgentService(agent, saver, conversations, users, locks,
                mock(ConversationMessageStore.class), new ObjectMapper(), traceMapper, null, null, null, null);

        service.streamForUser(1, 101, "查询库存金额").blockLast();

        RunnableConfig used = configCaptor.getValue();
        assertThat(used.metadata(MetricKnowledgeRuntime.METADATA_KEY)).isEmpty();
        verify(traceMapper, never()).insert(anyLong(), anyLong(), anyString(), anyString(),
                eq("METRIC_RETRIEVAL"), anyString());
    }

    @Test
    void prepareMetricFailureDegradesToEmptyRuntimeWithoutTrace() throws Exception {
        var agent = mock(ReactAgent.class);
        var end = mock(NodeOutput.class);
        when(end.isEND()).thenReturn(true);
        when(end.state()).thenReturn(new OverAllState(Map.of()));
        ArgumentCaptor<RunnableConfig> configCaptor = ArgumentCaptor.forClass(RunnableConfig.class);
        when(agent.stream(anyString(), configCaptor.capture())).thenReturn(Flux.just(end));
        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(101L, 1L)).thenReturn(new AiConversation());
        var users = mock(LoginUserService.class);
        var user = new LoginUser();
        user.setPermissionCodes(List.of("ai:assistant:use", "warehouse:query"));
        when(users.findByUserId(1L)).thenReturn(user);
        var locks = mock(ConversationExecutionLock.class);
        var lock = mock(RLock.class);
        when(locks.of(101)).thenReturn(lock);
        when(lock.tryLockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>(true));
        when(lock.unlockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>((Void) null));
        var saver = mock(RedisSaver.class);
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.empty());
        var traceMapper = mock(AiAgentTraceMapper.class);
        var metricService = mock(MetricKnowledgeService.class);
        when(metricService.startDeadline()).thenReturn(MetricDeadline.start(5000));
        when(metricService.prepareTurn(anyLong(), anyLong(), anyList(), anyString(), anyList(), any(),
                any(MetricDeadline.class))).thenThrow(new IllegalStateException("boom"));
        var service = new MainAgentService(agent, saver, conversations, users, locks,
                mock(ConversationMessageStore.class), new ObjectMapper(), traceMapper, null, null, null,
                metricService);

        service.streamForUser(1, 101, "查询库存金额").blockLast();

        MetricKnowledgeRuntime runtime = (MetricKnowledgeRuntime)
                configCaptor.getValue().metadata(MetricKnowledgeRuntime.METADATA_KEY).orElseThrow();
        assertThat(runtime.definitions()).isEmpty();
        assertThat(runtime.stateReplace()).isFalse();
        assertThat(runtime.rendered().text()).contains("暂时无法核实");
        verify(traceMapper, never()).insert(anyLong(), anyLong(), anyString(), anyString(),
                eq("METRIC_RETRIEVAL"), anyString());
    }

    @Test
    void resumeAfterConfirmationRevalidatesExistingKnowledgeWithoutNewRetrieval() throws Exception {
        var agent = mock(ReactAgent.class);
        var end = mock(NodeOutput.class);
        when(end.isEND()).thenReturn(true);
        when(end.state()).thenReturn(new OverAllState(Map.of()));
        MetricDefinition definition = new MetricDefinition(1005L, "库存金额", "库存资金占用金额",
                "库存数量 × 参考采购价", List.of(), List.of("参考价为空不按0计"), "元", "warehouse", 1, 2);
        Map<Long, MetricDefinition> existing = Map.of(1005L, definition);
        var runtime = new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_MAIN,
                existing, null, 12000);
        var turn = new MetricTurnResult(existing, existing, Set.of(), Set.of(), List.of(), true,
                com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot.empty(), 12000, 0, false, null, null);
        var metricService = mock(MetricKnowledgeService.class);
        when(metricService.startDeadline()).thenReturn(MetricDeadline.start(5000));
        when(metricService.revalidateOnly(anyList(), eq(existing), any(MetricDeadline.class))).thenReturn(turn);
        ArgumentCaptor<RunnableConfig> configCaptor = ArgumentCaptor.forClass(RunnableConfig.class);
        when(agent.stream(anyMap(), configCaptor.capture())).thenReturn(Flux.just(end));

        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(101L, 1L)).thenReturn(new AiConversation());
        var users = mock(LoginUserService.class);
        var user = new LoginUser();
        user.setPermissionCodes(List.of("ai:assistant:use", "warehouse:query"));
        when(users.findByUserId(1L)).thenReturn(user);
        var locks = mock(ConversationExecutionLock.class);
        var lock = mock(RLock.class);
        when(locks.of(101)).thenReturn(lock);
        when(lock.tryLockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>(true));
        when(lock.unlockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>((Void) null));
        var saver = mock(RedisSaver.class);
        var checkpoint = Checkpoint.builder().id("cp-1").nodeId("node-1").nextNodeId("end")
                .state(Map.of(MetricKnowledgeRuntime.STATE_KEY, existing)).build();
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        var traceMapper = mock(AiAgentTraceMapper.class);
        var applier = mock(ConfirmationApplier.class);
        var service = new MainAgentService(agent, saver, conversations, users, locks,
                mock(ConversationMessageStore.class), new ObjectMapper(), traceMapper, null, null, null,
                metricService);

        service.resumeAfterConfirmation(1L, 101L, "run-1", applier).blockLast();

        verify(applier).apply(any(RunnableConfig.class), eq(checkpoint));
        verify(metricService).revalidateOnly(anyList(), eq(existing), any(MetricDeadline.class));
        verify(metricService, never()).prepareTurn(anyLong(), anyLong(), anyList(), anyString(),
                anyList(), any(), any(MetricDeadline.class));
        MetricKnowledgeRuntime resumed = (MetricKnowledgeRuntime)
                configCaptor.getValue().metadata(MetricKnowledgeRuntime.METADATA_KEY).orElseThrow();
        assertThat(resumed.rendered().text()).contains("库存金额");
    }
}
