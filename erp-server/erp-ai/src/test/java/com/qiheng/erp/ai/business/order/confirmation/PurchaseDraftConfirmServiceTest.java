package com.qiheng.erp.ai.business.order.confirmation;

import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisSaver;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.main.MainAgentService;
import com.qiheng.erp.ai.business.conversation.ConversationMessageStore;
import com.qiheng.erp.ai.business.order.purchase.PurchaseDraftConfirmRequest;
import com.qiheng.erp.ai.business.order.purchase.PurchaseDraftExecution;
import com.qiheng.erp.ai.business.order.purchase.PurchaseOrderConfirmationStrategy;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiConversation;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiConversationMapper;
import com.qiheng.erp.ai.shared.agent.ConfirmationLease;
import com.qiheng.erp.common.exception.BizException;
import com.qiheng.erp.common.exception.ErrorCode;
import com.qiheng.erp.common.exception.ServiceUnavailableBizException;
import com.qiheng.erp.common.operation.BizOperationReceiptStore;
import com.qiheng.erp.common.operation.BusinessOperationTypes;
import com.qiheng.erp.common.operation.entity.BizOperationReceipt;
import com.qiheng.erp.purchase.domain.purchaseorder.dto.PurchaseOrderCreateDto;
import com.qiheng.erp.purchase.domain.purchaseorder.vo.PurchaseOrderDetailVo;
import com.qiheng.erp.purchase.domain.purchaseorder.vo.PurchaseOrderItemVo;
import com.qiheng.erp.purchase.service.IPurchaseOrderService;
import com.qiheng.erp.purchase.service.support.PurchaseOrderRequestFingerprint;
import com.qiheng.erp.security.domain.dto.LoginUser;
import com.qiheng.erp.security.service.LoginUserService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import reactor.core.publisher.Flux;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * 采购创建确认：会话锁内创建、回执幂等、矛盾状态拒绝与执行状态查询。
 *
 * @author Li
 * @since 2026-12-27
 */
class PurchaseDraftConfirmServiceTest {

    private static final String CALL_ID = "call-1";
    private static final String OPERATION_KEY = "PURCHASE_ORDER_CREATE:2:call-1";
    private static final String HITL_NODE = "_AGENT_HOOK_HITL";

    private ReactAgent agent;
    private CompiledGraph graph;
    private RedisSaver saver;
    private MainAgentService runs;
    private ConversationMessageStore messages;
    private BizOperationReceiptStore receipts;
    private IPurchaseOrderService purchaseOrders;
    private ConfirmationLease lease;
    private OrderConfirmationService service;

    @BeforeEach
    void setUp() {
        agent = mock(ReactAgent.class);
        graph = mock(CompiledGraph.class);
        when(agent.getAndCompileGraph()).thenReturn(graph);
        saver = mock(RedisSaver.class);
        runs = mock(MainAgentService.class);
        when(runs.currentRunIdForUser(1, 2)).thenReturn("run-1");
        messages = mock(ConversationMessageStore.class);
        receipts = mock(BizOperationReceiptStore.class);
        purchaseOrders = mock(IPurchaseOrderService.class);
        lease = mock(ConfirmationLease.class);
        when(lease.config()).thenReturn(RunnableConfig.builder().threadId("main:1:2").build());
        when(lease.startRun()).thenReturn(Flux.never());

        AiConversationMapper conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(2L, 1L)).thenReturn(new AiConversation());
        LoginUserService users = mock(LoginUserService.class);
        LoginUser user = new LoginUser();
        user.setPermissionCodes(List.of("ai:assistant:use", "purchase:create"));
        when(users.findByUserId(1L)).thenReturn(user);

        service = new OrderConfirmationService(agent, saver, runs, conversations, users, new ObjectMapper(),
                messages, List.of(new PurchaseOrderConfirmationStrategy()), receipts, purchaseOrders);
    }

    @Test
    void invalidFirstApprovalKeepsPendingCall() throws Exception {
        preparePendingCall("{}");
        var missing = new PurchaseDraftConfirmRequest("APPROVE", null, null, null, null);
        assertThatThrownBy(() -> service.confirmPurchaseCreateForUser(1, 2, CALL_ID, missing))
                .isInstanceOf(BizException.class).hasMessage("缺少采购参数");
        verify(lease).release();
        verify(lease, never()).startRun();
        verify(graph, never()).updateState(any(RunnableConfig.class), any());
        verify(purchaseOrders, never()).createDraftFromConfirmation(any());
    }

    @Test
    void guardBlockedPurchaseCreateDoesNotExecuteBusinessAndWritesNeedPrerequisite() throws Exception {
        preparePendingCall("""
                {"supplierId":"5","warehouseId":"6","expectedArrivalDate":"2026-12-30",
                 "items":[{"productId":"4","quantity":200}]}
                """);
        when(receipts.find(1L, BusinessOperationTypes.PURCHASE_ORDER_CREATE, OPERATION_KEY)).thenReturn(null);
        var guard = mock(com.qiheng.erp.ai.agent.knowledge.guard.ProcessKnowledgeGuard.class);
        var runtime = new com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime(
                com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime.AGENT_MAIN,
                Map.of(), 10000, 2000, List.of(), false, java.util.Set.of(), java.util.Set.of(), List.of());
        when(guard.runtimeFromState(any(), any())).thenReturn(runtime);
        when(guard.check(eq("prepare_purchase_order_draft"), any(), eq(runtime), eq("run-1")))
                .thenReturn(com.qiheng.erp.ai.agent.knowledge.guard.ProcessGuardResult.need(
                        "本次创建采购订单操作尚未执行，请先阅读以下操作规则，并重新确认操作条件。",
                        "创建采购订单操作规则\n仅允许选择可用供应商", List.of(), "PURCHASE_ORDER", "CREATE",
                        false, List.of()));
        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(2L, 1L)).thenReturn(new AiConversation());
        var users = mock(LoginUserService.class);
        var user = new LoginUser();
        user.setPermissionCodes(List.of("ai:assistant:use", "purchase:create"));
        when(users.findByUserId(1L)).thenReturn(user);
        var guarded = new OrderConfirmationService(agent, saver, runs, conversations, users, new ObjectMapper(),
                messages, List.of(new PurchaseOrderConfirmationStrategy()), receipts, purchaseOrders, guard);

        var outcome = guarded.confirmPurchaseCreateForUser(1, 2, CALL_ID, approveRequest());

        assertThat(outcome.response().purchaseOrderId()).isNull();
        assertThat(outcome.response().message()).contains("尚未执行");
        verify(purchaseOrders, never()).createDraftFromConfirmation(any());
        verify(lease).startRun();
        ArgumentCaptor<Map<String, Object>> state = ArgumentCaptor.forClass(Map.class);
        verify(graph).updateState(any(RunnableConfig.class), state.capture());
        ToolResponseMessage response = (ToolResponseMessage) ((List<?>) state.getValue().get("messages")).getFirst();
        assertThat(response.getResponses().getFirst().responseData())
                .contains("NEED_PREREQUISITE_KNOWLEDGE").contains("仅允许选择可用供应商");
        assertThat(state.getValue()).containsKey(
                com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime.STATE_KEY);
    }

    @Test
    void guardAllowedPurchaseCreatePersistsGuardStateAndCreatesOrder() throws Exception {
        preparePendingCall("""
                {"supplierId":"5","warehouseId":"6","expectedArrivalDate":"2026-12-30",
                 "items":[{"productId":"4","quantity":200}]}
                """);
        when(receipts.find(1L, BusinessOperationTypes.PURCHASE_ORDER_CREATE, OPERATION_KEY)).thenReturn(null);
        when(purchaseOrders.createDraftFromConfirmation(any())).thenReturn(purchaseDetail());
        var guard = mock(com.qiheng.erp.ai.agent.knowledge.guard.ProcessKnowledgeGuard.class);
        var rule = new com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge(1L, "PROCESS",
                "PURCHASE_ORDER", "", "采购订单流程", List.of(), "说明", "流程正文", 1, 1);
        var runtime = new com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime(
                com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime.AGENT_MAIN,
                Map.of(1L, rule), 10000, 2000, List.of(), false, java.util.Set.of(), java.util.Set.of(), List.of());
        when(guard.runtimeFromState(any(), any())).thenReturn(runtime);
        when(guard.check(eq("prepare_purchase_order_draft"), any(), eq(runtime), eq("run-1")))
                .thenReturn(com.qiheng.erp.ai.agent.knowledge.guard.ProcessGuardResult.allowed(
                        "PURCHASE_ORDER", "CREATE"));
        var conversations = mock(AiConversationMapper.class);
        when(conversations.selectOwned(2L, 1L)).thenReturn(new AiConversation());
        var users = mock(LoginUserService.class);
        var user = new LoginUser();
        user.setPermissionCodes(List.of("ai:assistant:use", "purchase:create"));
        when(users.findByUserId(1L)).thenReturn(user);
        var guarded = new OrderConfirmationService(agent, saver, runs, conversations, users, new ObjectMapper(),
                messages, List.of(new PurchaseOrderConfirmationStrategy()), receipts, purchaseOrders, guard);

        var outcome = guarded.confirmPurchaseCreateForUser(1, 2, CALL_ID, approveRequest());

        assertThat(outcome.response().outcome()).isEqualTo("CONFIRMED");
        verify(purchaseOrders).createDraftFromConfirmation(any());
        ArgumentCaptor<Map<String, Object>> states = ArgumentCaptor.forClass(Map.class);
        // 预检状态一次更新；业务成功后清扫临时凭证与 Tool Response 合并为同一次更新，避免真实图生成新 Checkpoint ID 后旧 ID 失效
        verify(graph, org.mockito.Mockito.times(2)).updateState(any(RunnableConfig.class), states.capture());
        assertThat(states.getAllValues())
                .anySatisfy(state -> assertThat(state).containsKey(
                        com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime.STATE_KEY));
        assertThat(states.getAllValues().getLast())
                .containsKeys("messages",
                        com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime.STATE_KEY,
                        com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime.GUARD_TEMP_STATE_KEY);
    }

    private void preparePendingCall(String arguments) {
        Checkpoint checkpoint = checkoutWithMessages(List.of(assistantCall(arguments)));
        when(checkpoint.getNextNodeId()).thenReturn(HITL_NODE);
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        when(runs.acquireConfirmationLease(1, 2, "run-1")).thenReturn(lease);
        when(lease.checkpoint()).thenReturn(checkpoint);
    }

    @Test
    void priceFilledFromSupplierDoesNotCountAsUserEdit() throws Exception {
        preparePendingCall("""
                {"supplierId":"5","warehouseId":"6","expectedArrivalDate":"2026-12-30",
                 "items":[{"productId":"4","quantity":200}]}
                """);
        PurchaseOrderDetailVo detail = purchaseDetail();
        detail.getItems().getFirst().setMatchesLatestPrice(true);
        when(purchaseOrders.createDraftFromConfirmation(any())).thenReturn(detail);
        var request = new PurchaseDraftConfirmRequest("APPROVE", null, approveRequest().params(), null, null);
        service.confirmPurchaseCreateForUser(1, 2, CALL_ID, request);
        ArgumentCaptor<Map<String, Object>> state = ArgumentCaptor.forClass(Map.class);
        verify(graph).updateState(any(RunnableConfig.class), state.capture());
        ToolResponseMessage response = (ToolResponseMessage) ((List<?>) state.getValue().get("messages")).getFirst();
        assertThat(response.getResponses().getFirst().responseData()).contains("用户批准了创建");
    }

    @Test
    void suppliedPriceRemainsAnEditWhenModelSpecifiedAnotherPrice() throws Exception {
        preparePendingCall("""
                {"supplierId":"5","warehouseId":"6","expectedArrivalDate":"2026-12-30",
                 "items":[{"productId":"4","quantity":200,"unitPrice":11}]}
                """);
        PurchaseOrderDetailVo detail = purchaseDetail();
        detail.getItems().getFirst().setMatchesLatestPrice(true);
        when(purchaseOrders.createDraftFromConfirmation(any())).thenReturn(detail);
        var request = new PurchaseDraftConfirmRequest("APPROVE", null, approveRequest().params(), null, null);
        service.confirmPurchaseCreateForUser(1, 2, CALL_ID, request);
        ArgumentCaptor<Map<String, Object>> state = ArgumentCaptor.forClass(Map.class);
        verify(graph).updateState(any(RunnableConfig.class), state.capture());
        ToolResponseMessage response = (ToolResponseMessage) ((List<?>) state.getValue().get("messages")).getFirst();
        assertThat(response.getResponses().getFirst().responseData())
                .contains("用户修改了参数并确认创建").doesNotContain("matchesLatestPrice");
    }

    @Test
    void receiptRecoveryUsesPriceAtCreationWithoutRecreatingOrder() throws Exception {
        preparePendingCall("""
                {"supplierId":"5","warehouseId":"6","expectedArrivalDate":"2026-12-30",
                 "items":[{"productId":"4","quantity":200}]}
                """);
        BizOperationReceipt stored = receipt();
        stored.setExecutionResult(stored.getExecutionResult().replace("\"unitPrice\":12.50",
                "\"unitPrice\":12.50,\"matchesLatestPrice\":true"));
        when(receipts.find(1L, BusinessOperationTypes.PURCHASE_ORDER_CREATE, OPERATION_KEY)).thenReturn(stored);
        var request = new PurchaseDraftConfirmRequest("APPROVE", null, null, null, null);
        service.confirmPurchaseCreateForUser(1, 2, CALL_ID, request);
        verify(purchaseOrders, never()).createDraftFromConfirmation(any());
        ArgumentCaptor<Map<String, Object>> state = ArgumentCaptor.forClass(Map.class);
        verify(graph).updateState(any(RunnableConfig.class), state.capture());
        ToolResponseMessage response = (ToolResponseMessage) ((List<?>) state.getValue().get("messages")).getFirst();
        assertThat(response.getResponses().getFirst().responseData()).contains("用户批准了创建");
    }

    @Test
    void approveCreatesPurchaseWithServerKeyAndWritesToolResponse() throws Exception {
        Checkpoint checkpoint = checkoutWithMessages(List.of(assistantCall("{}")));
        when(checkpoint.getNextNodeId()).thenReturn(HITL_NODE);
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        when(runs.acquireConfirmationLease(1, 2, "run-1")).thenReturn(lease);
        when(lease.checkpoint()).thenReturn(checkpoint);
        when(receipts.find(1L, BusinessOperationTypes.PURCHASE_ORDER_CREATE, OPERATION_KEY)).thenReturn(null);
        when(purchaseOrders.createDraftFromConfirmation(any())).thenReturn(purchaseDetail());

        var outcome = service.confirmPurchaseCreateForUser(1, 2, CALL_ID, approveRequest());

        assertThat(outcome.response().outcome()).isEqualTo("CONFIRMED");
        assertThat(outcome.response().purchaseOrderId()).isEqualTo("7001");
        assertThat(outcome.response().orderNo()).isEqualTo("PO001");
        assertThat(outcome.outputs()).isNotNull();

        ArgumentCaptor<PurchaseOrderCreateDto> dto = ArgumentCaptor.forClass(PurchaseOrderCreateDto.class);
        verify(purchaseOrders).createDraftFromConfirmation(dto.capture());
        assertThat(dto.getValue().getIdempotencyKey()).isEqualTo(OPERATION_KEY);

        ArgumentCaptor<Map<String, Object>> state = ArgumentCaptor.forClass(Map.class);
        verify(graph).updateState(any(RunnableConfig.class), state.capture());
        ToolResponseMessage response = (ToolResponseMessage) ((List<?>) state.getValue().get("messages")).getFirst();
        assertThat(response.getResponses().getFirst().responseData())
                .contains("用户修改了参数并确认创建")
                .contains("PO001");
    }

    @Test
    void repeatedApproveAfterResponseLossReturnsAlreadyConfirmedWithoutAcquiringLock() throws Exception {
        Checkpoint checkpoint = checkoutWithMessages(List.of(
                assistantCall("{}"),
                ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse(
                        CALL_ID, "prepare_purchase_order_draft", "用户批准了创建，采购单 PO001 已生成草稿。"))).build()));
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        when(receipts.find(1L, BusinessOperationTypes.PURCHASE_ORDER_CREATE, OPERATION_KEY))
                .thenReturn(receipt());

        var outcome = service.confirmPurchaseCreateForUser(1, 2, CALL_ID, approveRequest());

        assertThat(outcome.response().outcome()).isEqualTo("ALREADY_CONFIRMED");
        assertThat(outcome.response().alreadyResolved()).isTrue();
        assertThat(outcome.outputs()).isNull();
        verify(runs, never()).acquireConfirmationLease(anyLong(), anyLong(), any());
        verify(purchaseOrders, never()).createDraftFromConfirmation(any());
    }

    @Test
    void rejectAfterPurchaseCreatedIsRejected() {
        Checkpoint checkpoint = checkoutWithMessages(List.of(assistantCall("{}")));
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        when(receipts.find(1L, BusinessOperationTypes.PURCHASE_ORDER_CREATE, OPERATION_KEY))
                .thenReturn(receipt());
        PurchaseDraftConfirmRequest request = new PurchaseDraftConfirmRequest(
                "REJECT", null, null, List.of("数量不合适"), "重新计算");

        assertThatThrownBy(() -> service.confirmPurchaseCreateForUser(1, 2, CALL_ID, request))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("采购单已创建");
    }

    @Test
    void businessFailureWritesFailedToolResponse() throws Exception {
        Checkpoint checkpoint = checkoutWithMessages(List.of(assistantCall("{}")));
        when(checkpoint.getNextNodeId()).thenReturn(HITL_NODE);
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        when(runs.acquireConfirmationLease(1, 2, "run-1")).thenReturn(lease);
        when(lease.checkpoint()).thenReturn(checkpoint);
        when(receipts.find(1L, BusinessOperationTypes.PURCHASE_ORDER_CREATE, OPERATION_KEY)).thenReturn(null);
        when(purchaseOrders.createDraftFromConfirmation(any())).thenThrow(new BizException(10005, "供应商已停用"));

        var outcome = service.confirmPurchaseCreateForUser(1, 2, CALL_ID, approveRequest());

        assertThat(outcome.response().outcome()).isEqualTo("FAILED_REPORTED");
        assertThat(outcome.response().message()).contains("供应商已停用");
        ArgumentCaptor<Map<String, Object>> state = ArgumentCaptor.forClass(Map.class);
        verify(graph).updateState(any(RunnableConfig.class), state.capture());
        ToolResponseMessage response = (ToolResponseMessage) ((List<?>) state.getValue().get("messages")).getFirst();
        assertThat(response.getResponses().getFirst().responseData())
                .contains("创建未通过")
                .contains("供应商已停用");
    }

    @Test
    void purchaseCreatedButCheckpointWriteFailsReturnsPendingConfirmation() throws Exception {
        Checkpoint checkpoint = checkoutWithMessages(List.of(assistantCall("{}")));
        when(checkpoint.getNextNodeId()).thenReturn(HITL_NODE);
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        when(runs.acquireConfirmationLease(1, 2, "run-1")).thenReturn(lease);
        when(lease.checkpoint()).thenReturn(checkpoint);
        when(receipts.find(1L, BusinessOperationTypes.PURCHASE_ORDER_CREATE, OPERATION_KEY)).thenReturn(null);
        when(purchaseOrders.createDraftFromConfirmation(any())).thenReturn(purchaseDetail());
        when(graph.updateState(any(RunnableConfig.class), any())).thenThrow(new IllegalStateException("redis down"));

        var outcome = service.confirmPurchaseCreateForUser(1, 2, CALL_ID, approveRequest());

        assertThat(outcome.response().outcome()).isEqualTo("BUSINESS_CREATED_CONFIRMATION_PENDING");
        assertThat(outcome.response().orderNo()).isEqualTo("PO001");
        assertThat(outcome.outputs()).isNull();
        verify(lease).release();
    }

    @Test
    void existingReceiptWithMismatchedParametersIsRejected() throws Exception {
        Checkpoint checkpoint = checkoutWithMessages(List.of(assistantCall("{}")));
        when(checkpoint.getNextNodeId()).thenReturn(HITL_NODE);
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        when(runs.acquireConfirmationLease(1, 2, "run-1")).thenReturn(lease);
        when(lease.checkpoint()).thenReturn(checkpoint);
        BizOperationReceipt receipt = receipt();
        receipt.setRequestHash("different-hash");
        when(receipts.find(1L, BusinessOperationTypes.PURCHASE_ORDER_CREATE, OPERATION_KEY)).thenReturn(receipt);

        assertThatThrownBy(() -> service.confirmPurchaseCreateForUser(1, 2, CALL_ID, approveRequest()))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("确认参数与已创建采购单不一致");
        verify(purchaseOrders, never()).createDraftFromConfirmation(any());
    }

    @Test
    void existingReceiptCanContinueWithoutResendingParams() throws Exception {
        Checkpoint checkpoint = checkoutWithMessages(List.of(assistantCall("{}")));
        when(checkpoint.getNextNodeId()).thenReturn(HITL_NODE);
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        when(runs.acquireConfirmationLease(1, 2, "run-1")).thenReturn(lease);
        when(lease.checkpoint()).thenReturn(checkpoint);
        when(receipts.find(1L, BusinessOperationTypes.PURCHASE_ORDER_CREATE, OPERATION_KEY))
                .thenReturn(receipt());
        PurchaseDraftConfirmRequest continueRequest = new PurchaseDraftConfirmRequest(
                "APPROVE", null, null, null, null);

        var outcome = service.confirmPurchaseCreateForUser(1, 2, CALL_ID, continueRequest);

        assertThat(outcome.response().outcome()).isEqualTo("CONFIRMED");
        assertThat(outcome.response().orderNo()).isEqualTo("PO001");
        verify(purchaseOrders, never()).createDraftFromConfirmation(any());
        ArgumentCaptor<Map<String, Object>> state = ArgumentCaptor.forClass(Map.class);
        verify(graph).updateState(any(RunnableConfig.class), state.capture());
        ToolResponseMessage response = (ToolResponseMessage) ((List<?>) state.getValue().get("messages")).getFirst();
        assertThat(response.getResponses().getFirst().responseData()).contains("PO001");
    }

    @Test
    void rejectedResponseContainingCancelHintStillCountsAsRejected() {
        Checkpoint checkpoint = checkoutWithMessages(List.of(
                assistantCall("{}"),
                ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse(
                        CALL_ID, "prepare_purchase_order_draft",
                        "用户驳回了这次创建，未生成采购单。\n驳回原因：上次工具调用中断，请重新生成"))).build()));
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        when(receipts.find(1L, BusinessOperationTypes.PURCHASE_ORDER_CREATE, OPERATION_KEY)).thenReturn(null);

        PurchaseDraftExecution execution = service.queryPurchaseDraftExecution(1, 2, CALL_ID);

        assertThat(execution.confirmationStatus()).isEqualTo("REJECTED");
    }

    @Test
    void serviceUnavailableDoesNotReportBusinessFailure() throws Exception {
        Checkpoint checkpoint = checkoutWithMessages(List.of(assistantCall("{}")));
        when(checkpoint.getNextNodeId()).thenReturn(HITL_NODE);
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        when(runs.acquireConfirmationLease(1, 2, "run-1")).thenReturn(lease);
        when(lease.checkpoint()).thenReturn(checkpoint);
        when(receipts.find(1L, BusinessOperationTypes.PURCHASE_ORDER_CREATE, OPERATION_KEY)).thenReturn(null);
        when(purchaseOrders.createDraftFromConfirmation(any()))
                .thenThrow(new ServiceUnavailableBizException(ErrorCode.OPERATION_FAILED, "采购服务暂不可用"));

        var outcome = service.confirmPurchaseCreateForUser(1, 2, CALL_ID, approveRequest());

        assertThat(outcome.response().outcome()).isEqualTo("RESULT_UNKNOWN");
        assertThat(outcome.outputs()).isNull();
        verify(graph, never()).updateState(any(RunnableConfig.class), any());
        verify(lease).release();
    }

    @Test
    void rejectAfterFailedResponseIsRejectedInsteadOfReportedAsRejected() {
        Checkpoint checkpoint = checkoutWithMessages(List.of(
                assistantCall("{}"),
                ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse(
                        CALL_ID, "prepare_purchase_order_draft", "创建未通过，未生成采购单：供应商已停用。"))).build()));
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(checkpoint));
        when(receipts.find(1L, BusinessOperationTypes.PURCHASE_ORDER_CREATE, OPERATION_KEY)).thenReturn(null);
        PurchaseDraftConfirmRequest request = new PurchaseDraftConfirmRequest(
                "REJECT", null, null, List.of("数量不合适"), "重新计算");

        assertThatThrownBy(() -> service.confirmPurchaseCreateForUser(1, 2, CALL_ID, request))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("不能重复驳回");
    }

    @Test
    void executionQueryReturnsPendingAndResolvedStates() {
        Checkpoint pending = checkoutWithMessages(List.of(assistantCall("{}")));
        when(pending.getNextNodeId()).thenReturn(HITL_NODE);
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(pending));
        when(receipts.find(1L, BusinessOperationTypes.PURCHASE_ORDER_CREATE, OPERATION_KEY)).thenReturn(null);

        PurchaseDraftExecution pendingExecution = service.queryPurchaseDraftExecution(1, 2, CALL_ID);
        assertThat(pendingExecution.executed()).isFalse();
        assertThat(pendingExecution.confirmationStatus()).isEqualTo("PENDING");

        Checkpoint resolved = checkoutWithMessages(List.of(
                assistantCall("{}"),
                ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse(
                        CALL_ID, "prepare_purchase_order_draft", "用户批准了创建，采购单 PO001 已生成草稿。"))).build()));
        when(saver.get(any(RunnableConfig.class))).thenReturn(Optional.of(resolved));
        when(receipts.find(1L, BusinessOperationTypes.PURCHASE_ORDER_CREATE, OPERATION_KEY))
                .thenReturn(receipt());

        PurchaseDraftExecution done = service.queryPurchaseDraftExecution(1, 2, CALL_ID);
        assertThat(done.executed()).isTrue();
        assertThat(done.confirmationStatus()).isEqualTo("RESOLVED");
        assertThat(done.orderNo()).isEqualTo("PO001");
    }

    private PurchaseDraftConfirmRequest approveRequest() {
        return new PurchaseDraftConfirmRequest("APPROVE", "采购数量调整为200件", Map.of(
                "supplierId", "5",
                "warehouseId", "6",
                "expectedArrivalDate", "2026-12-30",
                "remark", "",
                "items", List.of(Map.of(
                        "supplierProductId", "51",
                        "productId", "4",
                        "quantityPrecision", 0,
                        "quantity", new BigDecimal("200"),
                        "unitPrice", "12.50",
                        "remark", ""))
        ), null, null);
    }

    private BizOperationReceipt receipt() {
        return new BizOperationReceipt()
                .setUserId(1L)
                .setOperationType(BusinessOperationTypes.PURCHASE_ORDER_CREATE)
                .setOperationKey(OPERATION_KEY)
                .setRequestHash(approveRequestFingerprint())
                .setBusinessId("7001")
                .setBusinessNo("PO001")
                .setExecutionResult("{\"purchaseOrderId\":\"7001\",\"purchaseNo\":\"PO001\","
                        + "\"orderStatus\":\"DRAFT\",\"finalParams\":{\"supplierId\":\"5\",\"warehouseId\":\"6\","
                        + "\"expectedArrivalDate\":\"2026-12-30\",\"remark\":null,"
                        + "\"items\":[{\"productId\":\"4\",\"quantity\":200,\"unitPrice\":12.50,\"remark\":null}]}}");
    }

    private String approveRequestFingerprint() {
        PurchaseOrderCreateDto dto = new PurchaseOrderCreateDto();
        dto.setIdempotencyKey(OPERATION_KEY);
        dto.setSupplierId("5");
        dto.setWarehouseId("6");
        dto.setExpectedArrivalDate(LocalDate.of(2026, 12, 30));
        dto.setRemark("");
        com.qiheng.erp.purchase.domain.purchaseorder.dto.PurchaseOrderItemDto item =
                new com.qiheng.erp.purchase.domain.purchaseorder.dto.PurchaseOrderItemDto();
        item.setSupplierProductId("51");
        item.setProductId("4");
        item.setQuantityPrecision(0);
        item.setQuantity(new BigDecimal("200"));
        item.setUnitPrice(new BigDecimal("12.50"));
        item.setRemark("");
        dto.setItems(List.of(item));
        return PurchaseOrderRequestFingerprint.sha256(dto);
    }

    private PurchaseOrderDetailVo purchaseDetail() {
        PurchaseOrderDetailVo detail = new PurchaseOrderDetailVo();
        detail.setPurchaseOrderId(7001L);
        detail.setPurchaseNo("PO001");
        detail.setStatus("DRAFT");
        detail.setSupplierId(5L);
        detail.setWarehouseId(6L);
        detail.setExpectedArrivalDate(LocalDate.of(2026, 12, 30));
        detail.setRemark(null);
        PurchaseOrderItemVo item = new PurchaseOrderItemVo();
        item.setProductId(4L);
        item.setQuantity(new BigDecimal("200"));
        item.setUnitPrice(new BigDecimal("12.50"));
        item.setRemark(null);
        detail.setItems(List.of(item));
        return detail;
    }

    private AssistantMessage assistantCall(String arguments) {
        return AssistantMessage.builder()
                .toolCalls(List.of(new AssistantMessage.ToolCall(CALL_ID, "function",
                        "prepare_purchase_order_draft", arguments)))
                .build();
    }

    private Checkpoint checkoutWithMessages(List<Object> messages) {
        Checkpoint checkpoint = mock(Checkpoint.class);
        when(checkpoint.getId()).thenReturn("checkpoint-1");
        when(checkpoint.getState()).thenReturn(Map.of("messages", messages));
        return checkpoint;
    }
}
