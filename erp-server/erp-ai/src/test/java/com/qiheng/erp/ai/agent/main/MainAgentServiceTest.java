package com.qiheng.erp.ai.agent.main;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiConversation;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiConversationMapper;
import com.qiheng.erp.ai.business.conversation.ConversationExecutionLock;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.common.exception.BizException;
import com.qiheng.erp.returnorder.domain.vo.ReturnOrderDetailVo;
import com.qiheng.erp.returnorder.service.IReturnOrderService;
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
import org.springframework.ai.chat.messages.AssistantMessage;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisSaver;

import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import static org.mockito.Mockito.mock;

import com.qiheng.erp.ai.agent.main.AgentRunRecorder;
import com.qiheng.erp.ai.agent.runtime.interceptor.TrustedToolContextInterceptor;
import com.qiheng.erp.ai.business.conversation.ConversationMessageStore;
import com.qiheng.erp.ai.capability.experience.ExperienceTaskService;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiMessage;
/** 验证会话归属和可信身份在流启动前被固定。 */
class MainAgentServiceTest {
    @Test
    void registersCompletedRunWithoutChangingResultWhenRegistrationFails() throws Exception {
        var agent = mock(ReactAgent.class);
        var completedOutput = endOutput();
        when(agent.stream(anyString(), any(RunnableConfig.class))).thenReturn(Flux.just(completedOutput));
        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(101L, 1L)).thenReturn(new AiConversation());
        var users = mock(LoginUserService.class);
        var user = new LoginUser();
        user.setPermissionCodes(List.of("ai:assistant:use"));
        when(users.findByUserId(1L)).thenReturn(user);
        var locks = mock(ConversationExecutionLock.class);
        var lock = mock(RLock.class);
        when(locks.of(101)).thenReturn(lock);
        when(lock.tryLockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>(true));
        when(lock.unlockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>((Void) null));
        var tasks = mock(com.qiheng.erp.ai.capability.experience.ExperienceTaskService.class);
        doThrow(new IllegalStateException("登记失败")).when(tasks)
                .registerTerminal(eq(1L), eq(101L), eq("MAIN"), anyString(), eq("TASK_COMPLETED"), anyString());
        var service = new MainAgentService(agent, mock(RedisSaver.class), conversations, users, locks,
                mock(com.qiheng.erp.ai.business.conversation.ConversationMessageStore.class),
                new com.fasterxml.jackson.databind.ObjectMapper(), mock(AiAgentTraceMapper.class), null, tasks);

        service.streamForUser(1, 101, "查询库存").blockLast();

        verify(tasks).registerTerminal(eq(1L), eq(101L), eq("MAIN"), anyString(), eq("TASK_COMPLETED"), anyString());
        assertThat(service.currentForUser(1, 101).status()).isEqualTo("COMPLETED");
    }

    @Test
    void savesPendingToolEvenWhenConfirmationTextWriteFails() throws Exception {
        var store = mock(com.qiheng.erp.ai.business.conversation.ConversationMessageStore.class);
        var mapper = new com.fasterxml.jackson.databind.ObjectMapper();
        var service = new MainAgentService(mock(ReactAgent.class), mock(RedisSaver.class),
                mock(AiConversationMapper.class), mock(LoginUserService.class), mock(ConversationExecutionLock.class),
                store, mapper, mock(AiAgentTraceMapper.class));
        var checkpoint = mock(Checkpoint.class);
        var call = new AssistantMessage.ToolCall("c1", "function", "update_sales_order_draft", "{}");
        when(checkpoint.getState()).thenReturn(Map.of("messages", List.of(
                AssistantMessage.builder().content("请确认修改").toolCalls(List.of(call)).build())));
        var recorder = mock(AgentRunRecorder.class);
        doThrow(new IllegalStateException("正文写入失败")).when(recorder).assistantBeforeConfirmation(any());
        @SuppressWarnings("unchecked") var sink = (reactor.core.publisher.FluxSink<com.alibaba.cloud.ai.graph.NodeOutput>) mock(reactor.core.publisher.FluxSink.class);
        var method = MainAgentService.class.getDeclaredMethod("publishPendingConfirmation", Checkpoint.class,
                String.class, String.class, AgentRunRecorder.class, reactor.core.publisher.FluxSink.class);
        method.setAccessible(true);

        method.invoke(service, checkpoint, "run", "1:101", recorder, sink);

        var saved = ArgumentCaptor.forClass(com.qiheng.erp.ai.infrastructure.persistence.entity.AiMessage.class);
        verify(store).append(saved.capture());
        assertThat(saved.getValue().getKind()).isEqualTo("TOOL_CALL");
        assertThat(saved.getValue().getMessageKey()).isEqualTo("run:tool:c1");
        var output = ArgumentCaptor.forClass(com.alibaba.cloud.ai.graph.NodeOutput.class);
        verify(sink, times(2)).next(output.capture());
        assertThat(output.getAllValues()).extracting(com.alibaba.cloud.ai.graph.NodeOutput::node)
                .containsExactly("confirmation_text", "sales_order_draft");
        assertThat(output.getAllValues().getFirst().state().data())
                .containsEntry("callId", "c1").containsEntry("text", "请确认修改");
    }

    @Test
    void returnActionEventCarriesReturnType() throws Exception {
        var store = mock(com.qiheng.erp.ai.business.conversation.ConversationMessageStore.class);
        var returnOrders = mock(IReturnOrderService.class);
        var detail = new ReturnOrderDetailVo();
        detail.setReturnType("SALES_RETURN");
        when(returnOrders.getDetail(88L)).thenReturn(detail);
        var service = new MainAgentService(mock(ReactAgent.class), mock(RedisSaver.class),
                mock(AiConversationMapper.class), mock(LoginUserService.class), mock(ConversationExecutionLock.class),
                store, new com.fasterxml.jackson.databind.ObjectMapper(), mock(AiAgentTraceMapper.class), returnOrders);
        var checkpoint = mock(Checkpoint.class);
        var call = new AssistantMessage.ToolCall("c1", "function", "submit_return_order",
                "{\"request\":{\"returnOrderId\":\"88\",\"orderNo\":\"SR1\"}}");
        when(checkpoint.getState()).thenReturn(Map.of("messages", List.of(
                AssistantMessage.builder().content("请确认提交").toolCalls(List.of(call)).build())));
        var recorder = mock(AgentRunRecorder.class);
        @SuppressWarnings("unchecked") var sink = (reactor.core.publisher.FluxSink<com.alibaba.cloud.ai.graph.NodeOutput>) mock(reactor.core.publisher.FluxSink.class);
        var method = MainAgentService.class.getDeclaredMethod("publishPendingConfirmation", Checkpoint.class,
                String.class, String.class, AgentRunRecorder.class, reactor.core.publisher.FluxSink.class);
        method.setAccessible(true);

        method.invoke(service, checkpoint, "run", "1:101", recorder, sink);

        var output = ArgumentCaptor.forClass(com.alibaba.cloud.ai.graph.NodeOutput.class);
        verify(sink, atLeastOnce()).next(output.capture());
        var action = output.getAllValues().stream()
                .filter(item -> "return_order_action".equals(item.node()))
                .findFirst()
                .orElseThrow();
        assertThat(action.state().data()).containsEntry("returnType", "SALES_RETURN");
    }

    @Test
    void pairsInterruptedToolBeforeContinuingAndChecksOwnership() throws Exception {
        var agent = mock(ReactAgent.class);
        var saver = mock(RedisSaver.class);
        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(101L, 1L)).thenReturn(new AiConversation());
        var users = mock(LoginUserService.class);
        var user = new LoginUser(); user.setPermissionCodes(List.of("ai:assistant:use"));
        when(users.findByUserId(1L)).thenReturn(user);
        var locks = mock(ConversationExecutionLock.class);
        var lock = mock(RLock.class);
        when(locks.of(101)).thenReturn(lock);
        when(lock.tryLockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>(true));
        when(lock.unlockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>((Void) null));
        var checkpoint = mock(Checkpoint.class);
        when(checkpoint.getNextNodeId()).thenReturn("_AGENT_TOOL_");
        var call = new AssistantMessage.ToolCall("call1", "function", "query_sql_data", "{}");
        when(checkpoint.getState()).thenReturn(Map.of("messages", List.of(
                AssistantMessage.builder().toolCalls(List.of(call)).build())));
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        var graph = mock(com.alibaba.cloud.ai.graph.CompiledGraph.class);
        when(agent.getAndCompileGraph()).thenReturn(graph);
        var end = endOutput();
        when(agent.stream(anyString(), any(RunnableConfig.class))).thenReturn(Flux.just(end));
        var service = new MainAgentService(agent, saver, conversations, users, locks, mock(com.qiheng.erp.ai.business.conversation.ConversationMessageStore.class), new com.fasterxml.jackson.databind.ObjectMapper(), mock(AiAgentTraceMapper.class));

        service.streamForUser(1, 101, "继续").blockLast();
        var update = ArgumentCaptor.forClass(Map.class);
        verify(graph).updateState(any(RunnableConfig.class), update.capture());
        var result = (org.springframework.ai.chat.messages.ToolResponseMessage) ((List<?>) update.getValue().get("messages")).getFirst();
        assertThat(result.getResponses().getFirst().id()).isEqualTo("call1");
        assertThat(result.getResponses().getFirst().responseData()).contains("上次工具调用中断");
        assertThatThrownBy(() -> service.streamForUser(2, 101, "继续").blockLast())
                .hasMessage("会话不存在或无权访问");
        when(lock.tryLockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>(false));
        assertThatThrownBy(() -> service.streamForUser(1, 101, "继续").blockLast())
                .hasMessage("会话正在执行其他任务");
        verify(agent).stream(eq("继续"), any(RunnableConfig.class));
    }
    @Test
    void validatesOwnershipAndPassesTrustedIdentity() throws Exception {
        var agent = mock(ReactAgent.class);
        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(101L, 1L)).thenReturn(new AiConversation());
        var end = endOutput();
        when(agent.stream(anyString(), any(RunnableConfig.class))).thenReturn(Flux.just(end));
        var users = mock(LoginUserService.class);
        var user = new LoginUser(); user.setPermissionCodes(List.of("ai:assistant:use"));
        when(users.findByUserId(1L)).thenReturn(user);
        var locks = mock(ConversationExecutionLock.class);
        var lock = mock(RLock.class);
        when(locks.of(101)).thenReturn(lock);
        when(lock.tryLockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>(true));
        when(lock.unlockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>((Void) null));
        var store = mock(com.qiheng.erp.ai.business.conversation.ConversationMessageStore.class);
        var saver = mock(RedisSaver.class);
        var service = new MainAgentService(agent, saver, conversations, users, locks, store, new com.fasterxml.jackson.databind.ObjectMapper(), mock(AiAgentTraceMapper.class));

        user.setUserId(1L);
        try (var context = mockStatic(com.qiheng.erp.security.context.UserContext.class)) {
            context.when(com.qiheng.erp.security.context.UserContext::requireCurrentUser).thenReturn(user);
            var stream = service.streamForCurrentUser(101, "查询库存");
            context.verify(com.qiheng.erp.security.context.UserContext::requireCurrentUser);
            stream.blockLast();
        }
        assertThat(service.currentForUser(1, 101).status()).isEqualTo("COMPLETED");
        assertThatThrownBy(() -> service.currentForUser(2, 101))
                .isInstanceOf(BizException.class)
                .hasMessage("会话不存在或无权访问")
                .satisfies(error -> assertThat(((BizException) error).getCode()).isEqualTo(10002));
        service.streamForUser(1, 101, "继续").blockLast();
        verify(agent).stream(eq("继续"), any(RunnableConfig.class));
        var config = ArgumentCaptor.forClass(RunnableConfig.class);
        verify(agent).stream(eq("查询库存"), config.capture());
        assertThat(config.getValue().threadId()).hasValue("main:1:101");
        var trusted = (AgentToolContext) config.getValue().metadata(AgentToolContext.TRUSTED_CONTEXT).orElseThrow();
        assertThat(trusted.userId()).isEqualTo(1);
        assertThat(trusted.conversationId()).isEqualTo(101);
        assertThat(trusted.businessDate()).isNotBlank();
        assertThatThrownBy(() -> service.streamForUser(2, 101, "查询库存").blockLast())
                .hasMessage("会话不存在或无权访问");
        user.setPermissionCodes(List.of());
        assertThatThrownBy(() -> service.streamForUser(1, 101, "查询库存").blockLast())
                .hasMessage("当前用户无 AI 使用权限");
        user.setPermissionCodes(List.of("ai:assistant:use"));
        when(agent.stream(eq("执行失败"), any(RunnableConfig.class)))
                .thenReturn(Flux.error(new IllegalStateException("模型调用失败")));
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.empty());
        assertThatThrownBy(() -> service.streamForUser(1, 101, "执行失败").blockLast())
                .hasMessage("模型调用失败");
        assertThat(service.currentForUser(1, 101).status()).isEqualTo("FAILED");
        verify(store, times(2)).updateRunStatus(eq(1L), eq(101L), anyString(), eq("COMPLETED"), isNull());
        verify(store).updateRunStatus(eq(1L), eq(101L), anyString(), eq("FAILED"), eq("AGENT_EXECUTION_FAILED"));
        verify(lock, times(5)).unlockAsync(anyLong());
        verify(agent).stream(eq("执行失败"), any(RunnableConfig.class));
        verifyNoMoreInteractions(agent);
    }

    @Test
    void sendsNewInputWhenQuestionWasInterrupted() throws Exception {
        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(101L, 1L)).thenReturn(new AiConversation());
        var users = mock(LoginUserService.class);
        var user = new LoginUser();
        user.setPermissionCodes(List.of("ai:assistant:use"));
        when(users.findByUserId(1L)).thenReturn(user);
        var locks = mock(ConversationExecutionLock.class);
        var lock = mock(RLock.class);
        when(locks.of(101)).thenReturn(lock);
        when(lock.tryLockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>(true));
        when(lock.unlockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>((Void) null));
        var checkpoint = mock(Checkpoint.class);
        when(checkpoint.getNextNodeId()).thenReturn("_AGENT_TOOL_");
        var call = new AssistantMessage.ToolCall("ask1", "function", "ask_user", "{}");
        when(checkpoint.getState()).thenReturn(Map.of("messages", List.of(
                AssistantMessage.builder().toolCalls(List.of(call)).build())));
        var saver = mock(RedisSaver.class);
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        var agent = mock(ReactAgent.class);
        when(agent.getAndCompileGraph()).thenReturn(mock(com.alibaba.cloud.ai.graph.CompiledGraph.class));
        var end = endOutput();
        when(agent.stream(anyString(), any(RunnableConfig.class))).thenReturn(Flux.just(end));
        var service = new MainAgentService(agent, saver, conversations, users, locks, mock(com.qiheng.erp.ai.business.conversation.ConversationMessageStore.class), new com.fasterxml.jackson.databind.ObjectMapper(), mock(AiAgentTraceMapper.class));

        service.streamForUser(1, 101, "继续，查一号仓库").blockLast();
        verify(agent).stream(eq("继续，查一号仓库"), any(RunnableConfig.class));
        verify(agent).getAndCompileGraph();
    }

    @Test
    void acceptsPreviouslyRecordedInterruptedResult() throws Exception {
        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(101L, 1L)).thenReturn(new AiConversation());
        var users = mock(LoginUserService.class);
        var user = new LoginUser(); user.setPermissionCodes(List.of("ai:assistant:use"));
        when(users.findByUserId(1L)).thenReturn(user);
        var locks = mock(ConversationExecutionLock.class);
        var lock = mock(RLock.class);
        when(locks.of(101)).thenReturn(lock);
        when(lock.tryLockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>(true));
        when(lock.unlockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>((Void) null));
        var call = new AssistantMessage.ToolCall("ask1", "function", "ask_user", "{}");
        var response = org.springframework.ai.chat.messages.ToolResponseMessage.builder().responses(List.of(
                new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse("ask1", "ask_user",
                        "上次工具调用中断，未取得可确认的结果。"))).build();
        var checkpoint = mock(Checkpoint.class);
        when(checkpoint.getNextNodeId()).thenReturn("_AGENT_TOOL_");
        when(checkpoint.getState()).thenReturn(Map.of("messages", List.of(
                AssistantMessage.builder().toolCalls(List.of(call)).build(), response)));
        var saver = mock(RedisSaver.class);
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        var agent = mock(ReactAgent.class);
        var end = endOutput();
        when(agent.stream(anyString(), any(RunnableConfig.class))).thenReturn(Flux.just(end));
        var service = new MainAgentService(agent, saver, conversations, users, locks, mock(com.qiheng.erp.ai.business.conversation.ConversationMessageStore.class), new com.fasterxml.jackson.databind.ObjectMapper(), mock(AiAgentTraceMapper.class));

        service.streamForUser(1, 101, "继续").blockLast();
        verify(agent).stream(eq("继续"), any(RunnableConfig.class));
        verify(agent, never()).getAndCompileGraph();
    }

    @Test
    void resumeAfterConfirmationAppliesInsideConversationLock() throws Exception {
        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(101L, 1L)).thenReturn(new AiConversation());
        var users = mock(LoginUserService.class);
        var user = new LoginUser();
        user.setPermissionCodes(List.of("ai:assistant:use"));
        when(users.findByUserId(1L)).thenReturn(user);
        var locks = mock(ConversationExecutionLock.class);
        var lock = mock(RLock.class);
        when(locks.of(101)).thenReturn(lock);
        when(lock.tryLockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>(true));
        when(lock.unlockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>((Void) null));
        var checkpoint = mock(Checkpoint.class);
        var saver = mock(RedisSaver.class);
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        var agent = mock(ReactAgent.class);
        var end = endOutput();
        when(agent.stream(anyMap(), any(RunnableConfig.class))).thenReturn(Flux.just(end));
        var service = new MainAgentService(agent, saver, conversations, users, locks,
                mock(com.qiheng.erp.ai.business.conversation.ConversationMessageStore.class),
                new com.fasterxml.jackson.databind.ObjectMapper(), mock(AiAgentTraceMapper.class));
        var applied = new java.util.concurrent.atomic.AtomicBoolean();

        service.resumeAfterConfirmation(1, 101, "run", (config, current) -> applied.set(true)).blockLast();

        assertThat(applied).isTrue();
        verify(lock).tryLockAsync(anyLong());
        verify(agent).stream(anyMap(), any(RunnableConfig.class));
        verify(lock).unlockAsync(anyLong());
    }

    @Test
    void confirmationRetriesStreamConstructionOnlyBeforeSubscription() throws Exception {
        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(101L, 1L)).thenReturn(new AiConversation());
        var users = mock(LoginUserService.class);
        var user = new LoginUser();
        user.setPermissionCodes(List.of("ai:assistant:use"));
        when(users.findByUserId(1L)).thenReturn(user);
        var locks = mock(ConversationExecutionLock.class);
        var lock = mock(RLock.class);
        when(locks.of(101)).thenReturn(lock);
        when(lock.tryLockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>(true));
        when(lock.unlockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>((Void) null));
        var saver = mock(RedisSaver.class);
        var checkpoint = mock(Checkpoint.class);
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        var agent = mock(ReactAgent.class);
        var end = endOutput();
        when(agent.stream(anyMap(), any(RunnableConfig.class)))
                .thenThrow(new IllegalStateException("首次创建流失败"))
                .thenReturn(Flux.just(end))
                .thenReturn(Flux.error(new IllegalStateException("已开始运行")));
        var service = new MainAgentService(agent, saver, conversations, users, locks,
                mock(ConversationMessageStore.class), new ObjectMapper(), mock(AiAgentTraceMapper.class));

        var first = service.acquireConfirmationLease(1, 101, "first");
        first.startRun().blockLast();
        verify(lock).unlockAsync(anyLong());
        verify(agent, times(2)).stream(anyMap(), any(RunnableConfig.class));

        var second = service.acquireConfirmationLease(1, 101, "second");
        assertThatThrownBy(() -> second.startRun().blockLast()).hasMessage("已开始运行");
        verify(agent, times(3)).stream(anyMap(), any(RunnableConfig.class));
        verify(lock, times(2)).unlockAsync(anyLong());
    }

    @Test
    void resumeAfterConfirmationReportsBusyWhenLockIsHeld() throws Exception {
        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(101L, 1L)).thenReturn(new AiConversation());
        var users = mock(LoginUserService.class);
        var user = new LoginUser();
        user.setPermissionCodes(List.of("ai:assistant:use"));
        when(users.findByUserId(1L)).thenReturn(user);
        var locks = mock(ConversationExecutionLock.class);
        var lock = mock(RLock.class);
        when(locks.of(101)).thenReturn(lock);
        when(lock.tryLockAsync(anyLong())).thenReturn(new CompletableFutureWrapper<>(false));
        var service = new MainAgentService(mock(ReactAgent.class), mock(RedisSaver.class), conversations, users,
                locks, mock(com.qiheng.erp.ai.business.conversation.ConversationMessageStore.class),
                new com.fasterxml.jackson.databind.ObjectMapper(), mock(AiAgentTraceMapper.class));

        assertThatThrownBy(() -> service.resumeAfterConfirmation(1, 101, "run", (config, current) -> { })
                .blockLast()).hasMessage("会话正在执行其他任务");
    }

    @Test
    void cancelPendingConfirmationWritesCancelledRecordForPreviousRun() throws Exception {
        var store = mock(com.qiheng.erp.ai.business.conversation.ConversationMessageStore.class);
        when(store.latestRunId(1, 101)).thenReturn("run-old");
        var agent = mock(ReactAgent.class);
        var graph = mock(com.alibaba.cloud.ai.graph.CompiledGraph.class);
        when(agent.getAndCompileGraph()).thenReturn(graph);
        var service = new MainAgentService(agent, mock(RedisSaver.class), mock(AiConversationMapper.class),
                mock(LoginUserService.class), mock(ConversationExecutionLock.class), store,
                new com.fasterxml.jackson.databind.ObjectMapper(), mock(AiAgentTraceMapper.class));
        var checkpoint = mock(Checkpoint.class);
        when(checkpoint.getId()).thenReturn("checkpoint");
        var call = new AssistantMessage.ToolCall("c1", "function", "prepare_sales_order_draft", "{}");
        when(checkpoint.getState()).thenReturn(Map.of("messages", List.of(
                AssistantMessage.builder().toolCalls(List.of(call)).build())));
        var config = RunnableConfig.builder().threadId("main:1:101").build();
        var method = MainAgentService.class.getDeclaredMethod("cancelPendingConfirmation", Checkpoint.class,
                RunnableConfig.class, long.class, long.class);
        method.setAccessible(true);

        method.invoke(service, checkpoint, config, 1L, 101L);

        var state = ArgumentCaptor.forClass(Map.class);
        verify(graph).updateState(any(RunnableConfig.class), state.capture());
        var response = (org.springframework.ai.chat.messages.ToolResponseMessage)
                ((List<?>) state.getValue().get("messages")).getFirst();
        assertThat(response.getResponses().getFirst().responseData()).contains("用户未确认");

        var saved = ArgumentCaptor.forClass(com.qiheng.erp.ai.infrastructure.persistence.entity.AiMessage.class);
        verify(store).append(saved.capture());
        assertThat(saved.getValue().getKind()).isEqualTo("TOOL_RESULT");
        assertThat(saved.getValue().getRequestId()).isEqualTo("run-old");
        assertThat(saved.getValue().getMessageKey()).isEqualTo("run-old:tool-result:c1");
        assertThat(saved.getValue().getContent()).contains("cancelled")
                .contains("prepare_sales_order_draft").contains("\"action\":\"CREATE\"");
        verify(store).updateRunStatus(1L, 101L, "run-old", "CANCELLED", null);
    }

    /** 模拟框架正常执行到结束节点。 */
    private static com.alibaba.cloud.ai.graph.NodeOutput endOutput() {
        var output = mock(com.alibaba.cloud.ai.graph.NodeOutput.class);
        when(output.isEND()).thenReturn(true);
        when(output.state()).thenReturn(new com.alibaba.cloud.ai.graph.OverAllState(Map.of()));
        return output;
    }
}
