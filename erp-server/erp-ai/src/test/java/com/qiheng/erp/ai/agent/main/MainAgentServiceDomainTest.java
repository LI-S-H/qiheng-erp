package com.qiheng.erp.ai.agent.main;

import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisSaver;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.business.conversation.ConversationExecutionLock;
import com.qiheng.erp.ai.business.conversation.ConversationMessageStore;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeBlock;
import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainQueryDecision;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainRetrievalTrace;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainTurnResult;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainTurnTrace;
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
import com.qiheng.erp.ai.shared.agent.ConfirmationApplier;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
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

class MainAgentServiceDomainTest {

    private DomainKnowledgeBlock block(long id, String content) {
        return new DomainKnowledgeBlock(id, 10, 1, null, "标题" + id, "文档 > 标题" + id, content,
                com.qiheng.erp.search.domain.KnowledgeTextUtils.sha256(content), 20, 1, true);
    }

    private DomainTurnResult domainTurn(Map<Long, DomainKnowledgeBlock> blocks) {
        var runtime = new DomainKnowledgeRuntime(DomainKnowledgeRuntime.AGENT_MAIN, blocks, 17000, 2000,
                List.of(), true, Set.of(), Set.of(), Set.of());
        var trace = new DomainTurnTrace("user_turn",
                DomainQueryDecision.retrieve("改写", false, null, "m", 1),
                new DomainRetrievalTrace("user_turn", "问题", "改写", true, false, null, 1, 1, List.of(),
                        List.of(), List.of(), 0.6, List.of(), List.of(), List.of(), "m", false, false, false,
                        List.of(), 2, 3, 5),
                List.of(), List.of(), List.of(), Map.of(), List.of(), 1, 1, List.of(), 5);
        return new DomainTurnResult(blocks, blocks, Set.of(), Set.of(), Set.of(), Map.of(), List.of(), Map.of(),
                List.of(), true, 17000, 2000, trace);
    }

    private void prepareCommon(ReactAgent agent, ArgumentCaptor<RunnableConfig> configCaptor) throws Exception {
        var end = mock(NodeOutput.class);
        when(end.isEND()).thenReturn(true);
        when(end.state()).thenReturn(new OverAllState(Map.of()));
        when(agent.stream(anyString(), configCaptor.capture())).thenReturn(Flux.just(end));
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
    void newUserTurnAutoPreparesDomainKnowledgeAndRecordsRetrievalAndInjectionTrace() throws Exception {
        var agent = mock(ReactAgent.class);
        ArgumentCaptor<RunnableConfig> configCaptor = ArgumentCaptor.forClass(RunnableConfig.class);
        prepareCommon(agent, configCaptor);
        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(101L, 1L)).thenReturn(new AiConversation());
        var locks = mock(ConversationExecutionLock.class);
        var lock = mock(RLock.class);
        var users = users(locks, lock);
        var saver = mock(RedisSaver.class);
        var existing = Map.of(201L, block(201, "历史领域知识"));
        var checkpoint = Checkpoint.builder().id("cp-1").nodeId("node").nextNodeId("end")
                .state(Map.of(DomainKnowledgeRuntime.STATE_KEY, existing)).build();
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        var traceMapper = mock(AiAgentTraceMapper.class);
        var domainService = mock(DomainKnowledgeService.class);
        var turn = domainTurn(Map.of(301L, block(301, "新领域知识")));
        when(domainService.prepareTurn(eq("仓库为什么积压"), anyList(), eq(existing), eq("user_turn"), eq(false)))
                .thenReturn(turn);
        var service = new MainAgentService(agent, saver, conversations, users, locks,
                mock(ConversationMessageStore.class), new ObjectMapper(), traceMapper, null, null, null, null,
                domainService);
        service.streamForUser(1, 101, "仓库为什么积压").blockLast();
        verify(domainService).prepareTurn(eq("仓库为什么积压"), anyList(), eq(existing), eq("user_turn"),
                eq(false));
        DomainKnowledgeRuntime usedDomain = (DomainKnowledgeRuntime)
                configCaptor.getValue().metadata(DomainKnowledgeRuntime.METADATA_KEY).orElseThrow();
        assertThat(usedDomain.rendered().text()).contains("新领域知识");
        ArgumentCaptor<String> content = ArgumentCaptor.forClass(String.class);
        verify(traceMapper).insert(eq(1L), eq(101L), anyString(), eq("MAIN"), eq("DOMAIN_RETRIEVAL"),
                content.capture());
        assertThat(content.getValue()).contains("\"trigger\":\"user_turn\"");
        ArgumentCaptor<String> injection = ArgumentCaptor.forClass(String.class);
        verify(traceMapper).insert(eq(1L), eq(101L), anyString(), eq("MAIN"), eq("DOMAIN_INJECTION"),
                injection.capture());
        assertThat(injection.getValue()).contains("renderedIds").contains("301");
    }

    @Test
    void domainFailureDegradesWithoutBreakingMetricAndDisabledKeepsOriginalPath() throws Exception {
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
        var domainService = mock(DomainKnowledgeService.class);
        when(domainService.prepareTurn(anyString(), anyList(), any(), anyString(), anyBoolean()))
                .thenThrow(new IllegalStateException("domain boom"));
        MetricDefinition definition = new MetricDefinition(1005L, "库存金额", "说明", "公式", List.of(), List.of(),
                "元", "warehouse", 1, 1);
        var metricRuntime = new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_MAIN,
                Map.of(1005L, definition), null, 12000);
        var metricTrace = new MetricRetrievalTrace("问题", MetricExtraction.EMPTY, false, 0, List.of(), List.of(),
                List.of(), 0.7, false, false, null, 0, 0, 1, List.of(), List.of());
        var metricService = mock(MetricKnowledgeService.class);
        when(metricService.startDeadline()).thenReturn(MetricDeadline.start(5000));
        when(metricService.prepareTurn(anyLong(), anyLong(), anyList(), anyString(), anyList(), any(),
                any(MetricDeadline.class))).thenReturn(new MetricTurnResult(Map.of(), Map.of(1005L, definition),
                Set.of(), Set.of(), List.of(), true, com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot.empty(),
                12000, 0, false, null, metricTrace));
        var service = new MainAgentService(agent, saver, conversations, users, locks,
                mock(ConversationMessageStore.class), new ObjectMapper(), traceMapper, null, null, null,
                metricService, domainService);
        service.streamForUser(1, 101, "查指标").blockLast();
        RunnableConfig used = configCaptor.getValue();
        MetricKnowledgeRuntime usedMetric = (MetricKnowledgeRuntime)
                used.metadata(MetricKnowledgeRuntime.METADATA_KEY).orElseThrow();
        assertThat(usedMetric.rendered().text()).contains("库存金额");
        DomainKnowledgeRuntime degraded = (DomainKnowledgeRuntime)
                used.metadata(DomainKnowledgeRuntime.METADATA_KEY).orElseThrow();
        assertThat(degraded.stateReplace()).isFalse();
        assertThat(degraded.rendered().text()).contains("暂时无法核实");
        verify(traceMapper).insert(anyLong(), anyLong(), anyString(), eq("MAIN"), eq("METRIC_RETRIEVAL"),
                anyString());
        verify(traceMapper, never()).insert(anyLong(), anyLong(), anyString(), eq("MAIN"),
                eq("DOMAIN_RETRIEVAL"), anyString());
    }

    @Test
    void resumeAfterConfirmationRevalidatesDomainWithoutNewRetrieval() throws Exception {
        var agent = mock(ReactAgent.class);
        ArgumentCaptor<RunnableConfig> configCaptor = ArgumentCaptor.forClass(RunnableConfig.class);
        var end = mock(NodeOutput.class);
        when(end.isEND()).thenReturn(true);
        when(end.state()).thenReturn(new OverAllState(Map.of()));
        when(agent.stream(anyMap(), configCaptor.capture())).thenReturn(Flux.just(end));
        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(101L, 1L)).thenReturn(new AiConversation());
        var locks = mock(ConversationExecutionLock.class);
        var lock = mock(RLock.class);
        var users = users(locks, lock);
        var existing = Map.of(201L, block(201, "已有领域知识"));
        var checkpoint = Checkpoint.builder().id("cp-1").nodeId("node").nextNodeId("end")
                .state(Map.of(DomainKnowledgeRuntime.STATE_KEY, existing)).build();
        var saver = mock(RedisSaver.class);
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        var traceMapper = mock(AiAgentTraceMapper.class);
        var domainService = mock(DomainKnowledgeService.class);
        var revalidated = new DomainTurnResult(existing, existing, Set.of(), Set.of(), Set.of(), Map.of(),
                List.of(), Map.of(), List.of(), true, 17000, 2000, null);
        when(domainService.revalidateOnly(eq(existing))).thenReturn(revalidated);
        var service = new MainAgentService(agent, saver, conversations, users, locks,
                mock(ConversationMessageStore.class), new ObjectMapper(), traceMapper, null, null, null, null,
                domainService);
        service.resumeAfterConfirmation(1L, 101L, "run-1", mock(ConfirmationApplier.class)).blockLast();
        verify(domainService).revalidateOnly(eq(existing));
        verify(domainService, never()).prepareTurn(anyString(), anyList(), any(), anyString(), anyBoolean());
        DomainKnowledgeRuntime revalidatedRuntime = (DomainKnowledgeRuntime)
                configCaptor.getValue().metadata(DomainKnowledgeRuntime.METADATA_KEY).orElseThrow();
        assertThat(revalidatedRuntime.rendered().text()).contains("已有领域知识");
        verify(traceMapper, never()).insert(anyLong(), anyLong(), anyString(), eq("MAIN"),
                eq("DOMAIN_RETRIEVAL"), anyString());
    }
}
