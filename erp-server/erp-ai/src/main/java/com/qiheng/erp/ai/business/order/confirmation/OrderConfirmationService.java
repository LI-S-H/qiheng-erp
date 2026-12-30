package com.qiheng.erp.ai.business.order.confirmation;

import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisSaver;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.business.order.purchase.PurchaseConfirmationKeys;
import com.qiheng.erp.ai.business.order.purchase.PurchaseDraftConfirmRequest;
import com.qiheng.erp.ai.business.order.purchase.PurchaseDraftConfirmResponse;
import com.qiheng.erp.ai.business.order.purchase.PurchaseDraftExecution;
import com.qiheng.erp.ai.business.order.purchase.PurchaseDraftReceipt;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.guard.ProcessGuardResult;
import com.qiheng.erp.ai.agent.knowledge.guard.ProcessKnowledgeGuard;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.infrastructure.trace.AiAgentTraceRecorder;
import com.qiheng.erp.ai.shared.agent.AgentRunResumePort;
import com.qiheng.erp.ai.shared.agent.ConfirmationExpiredException;
import com.qiheng.erp.ai.shared.agent.ConfirmationLease;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.ai.shared.text.TokenEstimator;
import com.qiheng.erp.ai.business.conversation.ConversationMessageStore;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiMessage;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiConversationMapper;
import com.qiheng.erp.ai.capability.sql.PermissionCodes;
import com.qiheng.erp.common.exception.BizException;
import com.qiheng.erp.common.exception.ErrorCode;
import com.qiheng.erp.common.exception.ServiceUnavailableBizException;
import com.qiheng.erp.common.operation.BizOperationReceiptStore;
import com.qiheng.erp.common.operation.BusinessOperationTypes;
import com.qiheng.erp.common.operation.entity.BizOperationReceipt;
import com.qiheng.erp.common.util.IdUtil;
import com.qiheng.erp.purchase.domain.purchaseorder.dto.PurchaseOrderCreateDto;
import com.qiheng.erp.purchase.domain.purchaseorder.dto.PurchaseOrderItemDto;
import com.qiheng.erp.purchase.domain.purchaseorder.vo.PurchaseOrderDetailVo;
import com.qiheng.erp.purchase.domain.purchaseorder.vo.PurchaseOrderItemVo;
import com.qiheng.erp.purchase.service.IPurchaseOrderService;
import com.qiheng.erp.purchase.service.support.PurchaseOrderRequestFingerprint;
import com.qiheng.erp.security.service.LoginUserService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import reactor.core.publisher.Flux;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

import com.qiheng.erp.ai.shared.constant.OrderToolNames;
/**
 * 单据确认的通用入口：校验检查点、选择策略、写回执并恢复运行。
 *
 * @author Li
 * @since 2026-11-25
 */
public final class OrderConfirmationService {

    private static final Logger log = LoggerFactory.getLogger(OrderConfirmationService.class);

    /** 恢复通道与图执行必须使用同一个运行标识。 */
    public record ResumedRun(String runId, Flux<NodeOutput> outputs) {
    }

    /** 采购创建确认结果：响应给前端，必要时附带继续运行的模型流与未启动成功时的锁释放回调。 */
    public record PurchaseConfirmOutcome(String runId, PurchaseDraftConfirmResponse response,
                                         Flux<NodeOutput> outputs, Runnable releaseOnStartFailure) {
    }

    private static final String HITL_NODE_PREFIX = "_AGENT_HOOK_HITL";
    private static final String PURCHASE_CREATE_TOOL = "prepare_purchase_order_draft";
    private static final String OUTCOME_CONFIRMED = "CONFIRMED";
    private static final String OUTCOME_REJECTED = "REJECTED";
    private static final String OUTCOME_FAILED_REPORTED = "FAILED_REPORTED";
    private static final String OUTCOME_ALREADY_CONFIRMED = "ALREADY_CONFIRMED";
    private static final String OUTCOME_PENDING_CONFIRMATION = "BUSINESS_CREATED_CONFIRMATION_PENDING";
    private static final String OUTCOME_PROCESSING = "PROCESSING";
    private static final String OUTCOME_RESULT_UNKNOWN = "RESULT_UNKNOWN";
    private static final String CONFIRMATION_PENDING = "PENDING";
    private static final String CONFIRMATION_RESOLVED = "RESOLVED";
    private static final String CONFIRMATION_REJECTED = "REJECTED";
    private static final String CONFIRMATION_CANCELLED = "CANCELLED";
    private static final String CONFIRMATION_EXPIRED = "EXPIRED";
    private static final String CONFIRMATION_UNKNOWN = "UNKNOWN";
    private static final String CONFIRMATION_FAILED = "FAILED";
    private static final List<String> CANCELLED_PREFIXES = List.of("用户未确认并开始了新的消息", "上次工具调用中断");
    private static final List<String> CREATED_PREFIXES = List.of("用户批准了创建，", "用户修改了参数并确认创建，");
    private static final String FAILED_PREFIX = "创建未通过，未生成";
    private static final String REJECTED_PREFIX = "用户驳回了这次创建";

    /** 已写入的确认结果类型，用于幂等与状态查询，不依赖模糊的自然语言匹配。 */
    private enum ResponseKind {
        CREATED, FAILED, REJECTED, CANCELLED, UNKNOWN
    }
    private static final String ACTION_CREATE = "CREATE";
    private static final String ACTION_UPDATE = "UPDATE";
    private static final String ACTION_SUBMIT = "SUBMIT";
    private static final String ACTION_CANCEL = "CANCEL";

    private static final Set<String> CREATE_STATUSES = Set.of("created", "edited", "rejected", "failed");
    private static final Set<String> UPDATE_STATUSES = Set.of("updated", "edited", "rejected", "failed");
    private static final Set<String> SUBMIT_STATUSES = Set.of("submitted", "rejected", "failed");
    private static final Set<String> CANCEL_STATUSES = Set.of("cancelled", "rejected", "failed");

    private final ReactAgent agent;
    private final RedisSaver saver;
    private final AgentRunResumePort runs;
    private final AiConversationMapper conversations;
    private final LoginUserService users;
    private final ObjectMapper mapper;
    private final ConversationMessageStore messages;
    private final List<OrderConfirmationStrategy> strategies;
    private final BizOperationReceiptStore operationReceipts;
    private final IPurchaseOrderService purchaseOrders;
    private final ProcessKnowledgeGuard processGuard;
    private final AiAgentTraceMapper traceMapper;

    /**
     * 注入图、检查点与会话校验依赖。
     *
     * @param agent 主智能体图
     * @param saver 检查点存储
     * @param runs 主智能体运行入口
     * @param conversations 会话数据访问
     * @param users 登录用户查询
     * @param mapper JSON 序列化组件
     * @param messages 会话消息存储
     * @param strategies 单据确认策略
     */
    public OrderConfirmationService(ReactAgent agent, RedisSaver saver, AgentRunResumePort runs,
                                    AiConversationMapper conversations, LoginUserService users,
                                    ObjectMapper mapper, ConversationMessageStore messages,
                                    List<OrderConfirmationStrategy> strategies) {
        this(agent, saver, runs, conversations, users, mapper, messages, strategies, null, null);
    }

    /**
     * 注入通用业务回执与采购幂等创建服务，用于 AI 直接编排采购草稿创建确认。
     *
     * @param operationReceipts 通用业务操作回执存储
     * @param purchaseOrders 采购单幂等创建服务
     */
    public OrderConfirmationService(ReactAgent agent, RedisSaver saver, AgentRunResumePort runs,
                                    AiConversationMapper conversations, LoginUserService users,
                                    ObjectMapper mapper, ConversationMessageStore messages,
                                    List<OrderConfirmationStrategy> strategies,
                                    BizOperationReceiptStore operationReceipts,
                                    IPurchaseOrderService purchaseOrders) {
        this(agent, saver, runs, conversations, users, mapper, messages, strategies, operationReceipts,
                purchaseOrders, null);
    }

    /** 注入业务写操作流程知识门禁；为空时保持原有写入路径（兼容旧测试与关闭流程知识配置）。 */
    public OrderConfirmationService(ReactAgent agent, RedisSaver saver, AgentRunResumePort runs,
                                    AiConversationMapper conversations, LoginUserService users,
                                    ObjectMapper mapper, ConversationMessageStore messages,
                                    List<OrderConfirmationStrategy> strategies,
                                    BizOperationReceiptStore operationReceipts,
                                    IPurchaseOrderService purchaseOrders, ProcessKnowledgeGuard processGuard) {
        this(agent, saver, runs, conversations, users, mapper, messages, strategies, operationReceipts,
                purchaseOrders, processGuard, null);
    }

    /** 完整构造：注入流程门禁与流水写入通道，用于确认直写/恢复路径记录实际执行结果。 */
    public OrderConfirmationService(ReactAgent agent, RedisSaver saver, AgentRunResumePort runs,
                                    AiConversationMapper conversations, LoginUserService users,
                                    ObjectMapper mapper, ConversationMessageStore messages,
                                    List<OrderConfirmationStrategy> strategies,
                                    BizOperationReceiptStore operationReceipts,
                                    IPurchaseOrderService purchaseOrders, ProcessKnowledgeGuard processGuard,
                                    AiAgentTraceMapper traceMapper) {
        this.agent = agent;
        this.saver = saver;
        this.runs = runs;
        this.conversations = conversations;
        this.users = users;
        this.mapper = mapper;
        this.messages = messages;
        this.strategies = List.copyOf(strategies);
        this.operationReceipts = operationReceipts;
        this.purchaseOrders = purchaseOrders;
        this.processGuard = processGuard;
        this.traceMapper = traceMapper;
    }

    /**
     * 提交草稿处置结果并启动恢复运行。
     *
     * @param userId 当前用户
     * @param conversationId 会话编号
     * @param toolCallId 待确认的工具调用编号
     * @param receipt 具体草稿回执
     * @return 恢复运行标识及图事件流
     * @throws Exception 校验或写入失败
     */
    public ResumedRun resolveDraftForUser(long userId, long conversationId, String toolCallId,
                                          Object receipt) throws Exception {
        return resolve(userId, conversationId, toolCallId, receipt, true);
    }

    /**
     * 提交提交/取消动作的处置结果并启动恢复运行。
     *
     * @param userId 当前用户
     * @param conversationId 会话编号
     * @param toolCallId 待确认的工具调用编号
     * @param receipt 具体动作回执
     * @return 恢复运行标识及图事件流
     * @throws Exception 校验或写入失败
     */
    public ResumedRun resolveActionForUser(long userId, long conversationId, String toolCallId,
                                           Object receipt) throws Exception {
        return resolve(userId, conversationId, toolCallId, receipt, false);
    }

    /**
     * 采购创建确认统一入口：在会话锁内执行业务幂等创建或驳回，并把真实结果写入 Checkpoint。
     *
     * <p>只有 Tool Response 写入成功后才会返回成功并启动后台模型运行；重复请求优先
     * 返回已完成结果，不重复创建采购单，也不重复启动模型。</p>
     *
     * @param userId 当前用户
     * @param conversationId 会话编号
     * @param toolCallId 待确认工具调用编号
     * @param request 用户确认请求
     * @return 确认结果与可选的后台运行流
     * @throws Exception 校验或写入失败
     */
    public PurchaseConfirmOutcome confirmPurchaseCreateForUser(long userId, long conversationId, String toolCallId,
                                                               PurchaseDraftConfirmRequest request) throws Exception {
        requireAccess(userId, conversationId);
        String decision = validateDecision(request);
        validateRequestLength(request);
        if (operationReceipts == null || purchaseOrders == null) {
            throw new IllegalStateException("采购草稿确认功能未启用");
        }
        RunnableConfig config = configOf(userId, conversationId);
        String runId = currentRunId(userId, conversationId);
        String operationKey = PurchaseConfirmationKeys.createOperationKey(conversationId, toolCallId);
        Checkpoint preCheckpoint = saver.get(config).orElseThrow(ConfirmationExpiredException::new);
        String preResponse = responseTextOf(preCheckpoint, toolCallId);
        BizOperationReceipt preReceipt = findReceipt(userId, operationKey);
        if (preResponse != null) {
            return alreadyHandledOutcome(userId, conversationId, toolCallId, decision, preResponse,
                    preReceipt, runId, operationKey, request);
        }
        if (PurchaseDraftConfirmRequest.DECISION_REJECT.equals(decision) && preReceipt != null) {
            throw new BizException(ErrorCode.STATUS_INVALID.getCode(), "采购单已创建，不能提交驳回结果");
        }
        ConfirmationLease lease;
        try {
            lease = runs.acquireConfirmationLease(userId, conversationId, runId);
        } catch (IllegalStateException error) {
            if (error.getMessage() != null && error.getMessage().contains("会话正在执行其他任务")) {
                return new PurchaseConfirmOutcome(runId, new PurchaseDraftConfirmResponse(
                        OUTCOME_PROCESSING, CONFIRMATION_PENDING, false, null, null, null,
                        "会话正在处理其他操作，请稍后重试"), null, null);
            }
            throw error;
        }
        try {
            Checkpoint checkpoint = lease.checkpoint();
            AssistantMessage.ToolCall call = pendingPurchaseCreateCall(checkpoint, toolCallId);
            BizOperationReceipt receipt = findReceipt(userId, operationKey);
            if (call == null) {
                String responseText = responseTextOf(checkpoint, toolCallId);
                if (responseText != null) {
                    // 另一个并发确认已在拿到锁后写入结果；这里释放本次租约再返回幂等结果。
                    lease.release();
                    return alreadyHandledOutcome(userId, conversationId, toolCallId, decision,
                            responseText, receipt, runId, operationKey, request);
                }
                throw new ConfirmationExpiredException();
            }
            Map<String, Object> draft = parseArguments(call.arguments());
            if (PurchaseDraftConfirmRequest.DECISION_REJECT.equals(decision)) {
                if (receipt != null) {
                    throw new BizException(ErrorCode.STATUS_INVALID.getCode(), "采购单已创建，不能提交驳回结果");
                }
                return rejectPurchaseDraft(lease, userId, conversationId, runId, call, request);
            }
            if (receipt != null) {
                // 业务已成功但上次 Checkpoint 写入失败：校验本次参数后复用真实回执完成确认。
                // 恢复已有业务结果不要求用户仍具备采购创建权限，避免撤销权限后会话无法继续。
                // 预算已满时预检写入的临时凭证在这里按 Checkpoint 恢复并清理，避免成功后仍可直接放行。
                ProcessKnowledgeRuntime recoveryRuntime = processGuard == null ? null
                        : processGuard.runtimeFromState(lease.checkpoint().getState(), mapper);
                return completePurchaseFromReceipt(lease, userId, conversationId, runId, call, draft,
                        receipt, operationKey, request, null, recoveryRuntime, lease.config(), lease.checkpoint());
            }
            requirePurchaseCreatePermission(userId);
            return approvePurchaseCreate(lease, userId, conversationId, runId, call, draft, operationKey, request);
        } catch (Exception error) {
            lease.release();
            throw error;
        }
    }

    /**
     * 查询采购草稿业务执行结果和 AI 确认状态，供刷新后恢复界面。
     *
     * @param userId 当前用户
     * @param conversationId 会话编号
     * @param toolCallId 草稿请求编号
     * @return 执行结果与确认状态
     */
    public PurchaseDraftExecution queryPurchaseDraftExecution(long userId, long conversationId, String toolCallId) {
        requireAccess(userId, conversationId);
        String operationKey = PurchaseConfirmationKeys.createOperationKey(conversationId, toolCallId);
        BizOperationReceipt receipt = operationReceipts == null ? null
                : findReceipt(userId, operationKey);
        String orderStatus = orderStatusOf(receipt);
        String purchaseOrderId = receipt == null ? null : receipt.getBusinessId();
        String orderNo = receipt == null ? null : receipt.getBusinessNo();
        LocalDateTime executeTime = receipt == null ? null : receipt.getCreateTime();
        Map<String, Object> finalParams = receipt == null ? null
                : OrderParams.sanitize(resolveFinalParamsOfReceipt(receipt), OrderTypeProfile.PURCHASE);
        String status;
        try {
            Optional<Checkpoint> checkpoint = saver.get(configOf(userId, conversationId));
            if (checkpoint.isEmpty()) {
                status = CONFIRMATION_UNKNOWN;
            } else {
                status = confirmationStatusOf(checkpoint.get(), toolCallId, receipt != null);
            }
        } catch (RuntimeException error) {
            log.warn("查询采购草稿确认状态失败 conversationId={} callId={}", conversationId, toolCallId, error);
            status = CONFIRMATION_UNKNOWN;
        }
        return new PurchaseDraftExecution(receipt != null, status, purchaseOrderId, orderNo,
                orderStatus, executeTime, finalParams);
    }

    /** 校验用户输入长度，避免超长文本写入 Checkpoint、工具结果与会话消息。 */
    private void validateRequestLength(PurchaseDraftConfirmRequest request) {
        if (request.userNote() != null && request.userNote().length() > 500) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "修改说明不能超过500个字符");
        }
        if (request.suggestion() != null && request.suggestion().length() > 500) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "补充要求不能超过500个字符");
        }
        if (request.reasons() != null) {
            if (request.reasons().size() > 20) {
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "驳回原因最多20项");
            }
            for (String reason : request.reasons()) {
                if (reason != null && reason.length() > 200) {
                    throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "单个驳回原因不能超过200个字符");
                }
            }
        }
    }

    /** 校验用户决定；只接受 APPROVE 或 REJECT。 */
    private String validateDecision(PurchaseDraftConfirmRequest request) {
        if (request == null || request.decision() == null || request.decision().isBlank()) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "请提供确认决定");
        }
        String decision = request.decision().trim().toUpperCase();
        if (!PurchaseDraftConfirmRequest.DECISION_APPROVE.equals(decision)
                && !PurchaseDraftConfirmRequest.DECISION_REJECT.equals(decision)) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "不支持的确认决定：" + request.decision());
        }
        return decision;
    }

    /** 读取当前轮次标识；没有历史轮次时生成新的运行标识。 */
    private String currentRunId(long userId, long conversationId) {
        String runId = runs.currentRunIdForUser(userId, conversationId);
        return runId == null ? UUID.randomUUID().toString() : runId;
    }

    /** 读取采购创建操作回执；测试未注入时返回 null。 */
    private BizOperationReceipt findReceipt(long userId, String operationKey) {
        if (operationReceipts == null) {
            return null;
        }
        return operationReceipts.find(userId, BusinessOperationTypes.PURCHASE_ORDER_CREATE, operationKey);
    }

    /** 已有关联确认结果时的幂等或冲突处理；按结构化结果类型判断，不跨类型误报成功。 */
    private PurchaseConfirmOutcome alreadyHandledOutcome(long userId, long conversationId, String toolCallId,
                                                         String decision, String responseText,
                                                         BizOperationReceipt receipt, String runId,
                                                         String operationKey,
                                                         PurchaseDraftConfirmRequest request) {
        ResponseKind kind = responseKindOf(responseText);
        if (kind == ResponseKind.CANCELLED) {
            if (receipt != null) {
                throw new BizException(ErrorCode.STATUS_INVALID.getCode(),
                        "采购单已创建，但 AI 确认已失效，请刷新会话查看");
            }
            throw new BizException(ErrorCode.STATUS_INVALID.getCode(), "确认已失效，请重新发起采购需求");
        }
        if (PurchaseDraftConfirmRequest.DECISION_REJECT.equals(decision)) {
            if (receipt != null) {
                throw new BizException(ErrorCode.STATUS_INVALID.getCode(), "采购单已创建，不能提交驳回结果");
            }
            if (kind != ResponseKind.REJECTED) {
                throw new BizException(ErrorCode.STATUS_INVALID.getCode(),
                        "该采购确认已处理，不能重复驳回，请刷新会话查看");
            }
            return new PurchaseConfirmOutcome(runId, new PurchaseDraftConfirmResponse(
                    OUTCOME_REJECTED, CONFIRMATION_REJECTED, true, null, null, null,
                    "该驳回已处理"), null, null);
        }
        if (kind == ResponseKind.FAILED || kind == ResponseKind.REJECTED) {
            throw new BizException(ErrorCode.STATUS_INVALID.getCode(),
                    "该采购确认已处理，请刷新会话查看结果");
        }
        if (receipt == null) {
            throw new BizException(ErrorCode.STATUS_INVALID.getCode(),
                    "该采购确认已处理，未找到创建结果，请刷新会话查看");
        }
        validateReceiptParams(receipt, operationKey, request);
        return new PurchaseConfirmOutcome(runId, new PurchaseDraftConfirmResponse(
                OUTCOME_ALREADY_CONFIRMED, CONFIRMATION_RESOLVED, true,
                receipt.getBusinessId(), receipt.getBusinessNo(), orderStatusOf(receipt),
                "该采购单已创建，无需重复确认"), null, null);
    }

    /** 驳回采购草稿：确认没有业务回执后写入 Tool Response 并恢复模型。 */
    private PurchaseConfirmOutcome rejectPurchaseDraft(ConfirmationLease lease, long userId, long conversationId,
                                                       String runId, AssistantMessage.ToolCall call,
                                                       PurchaseDraftConfirmRequest request)
            throws Exception {
        List<String> reasons = request.reasons() == null ? List.of() : request.reasons().stream()
                .filter(item -> item != null && !item.isBlank()).map(String::trim).distinct().toList();
        String suggestion = request.suggestion() == null ? null : request.suggestion().trim();
        if (reasons.isEmpty() && (suggestion == null || suggestion.isEmpty())) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "请说明驳回原因或补充要求");
        }
        Map<String, Object> draft = parseArguments(call.arguments());
        PurchaseDraftReceipt receipt = new PurchaseDraftReceipt("rejected", null, null, null, null,
                null, null, reasons, suggestion, null);
        writeDraftConfirmation(userId, conversationId, runId, lease.config(), lease.checkpoint(), call,
                draft, receipt, ACTION_CREATE);
        return new PurchaseConfirmOutcome(runId, new PurchaseDraftConfirmResponse(
                OUTCOME_REJECTED, CONFIRMATION_REJECTED, false, null, null, null, "已驳回采购草稿"),
                lease.startRun(), lease::release);
    }

    /** 调用采购服务幂等创建采购单，并把真实结果写入 Checkpoint。 */
    private PurchaseConfirmOutcome approvePurchaseCreate(ConfirmationLease lease, long userId, long conversationId,
                                                         String runId, AssistantMessage.ToolCall call,
                                                         Map<String, Object> draft, String operationKey,
                                                         PurchaseDraftConfirmRequest request) throws Exception {
        // 无效请求不代表采购执行失败，交给外层释放租约，保留待确认调用。
        PurchaseOrderCreateDto dto = toPurchaseCreateDto(request.params(), operationKey);
        ProcessKnowledgeRuntime guardRuntime = null;
        Map<String, Object> guardArgs = null;
        ProcessGuardResult guardCheckResult = null;
        RunnableConfig writeConfig = lease.config();
        Checkpoint writeCheckpoint = lease.checkpoint();
        if (processGuard != null) {
            guardArgs = parseArguments(call.arguments());
            guardRuntime = processGuard.runtimeFromState(writeCheckpoint.getState(), mapper);
            ProcessGuardResult guardResult = processGuard.check(PURCHASE_CREATE_TOOL, guardArgs, guardRuntime, runId);
            if (!guardResult.allowed()) {
                recordGuardTrace(userId, conversationId, runId, "confirmation_direct", call, guardResult,
                        guardRuntime, true, false, "BLOCKED", null, Map.of());
                writeToolResponse(writeConfig, writeCheckpoint, call, guardResult.toToolResponseJson(),
                        guardState(guardRuntime));
                return new PurchaseConfirmOutcome(runId, new PurchaseDraftConfirmResponse(
                        OUTCOME_FAILED_REPORTED, CONFIRMATION_RESOLVED, false, null, null, null,
                        guardResult.message()), lease.startRun(), lease::release);
            }
            guardCheckResult = guardResult;
            // 预检阶段保留临时凭证，实际创建前再次校验通过并初始化/保留状态
            RunnableConfig persisted = persistGuardState(writeConfig, writeCheckpoint, guardRuntime);
            if (persisted != null) {
                writeConfig = persisted;
                writeCheckpoint = latestCheckpoint(writeConfig, writeCheckpoint);
            }
        }
        PurchaseOrderDetailVo detail;
        try {
            detail = purchaseOrders.createDraftFromConfirmation(dto);
        } catch (ServiceUnavailableBizException error) {
            recordGuardTrace(userId, conversationId, runId, "confirmation_direct", call, guardCheckResult,
                    guardRuntime, guardCheckResult != null, false, "RESULT_UNKNOWN", true, Map.of());
            return purchaseResultUnknown(lease, runId, error.getMessage());
        } catch (BizException error) {
            BizOperationReceipt recovered = findReceipt(userId, operationKey);
            if (recovered != null) {
                return completePurchaseFromReceipt(lease, userId, conversationId, runId, call, draft,
                        recovered, operationKey, request, guardCheckResult, guardRuntime, writeConfig, writeCheckpoint);
            }
            if (isRetryableBusinessFailure(error)) {
                recordGuardTrace(userId, conversationId, runId, "confirmation_direct", call, guardCheckResult,
                        guardRuntime, guardCheckResult != null, false, "RESULT_UNKNOWN", true, Map.of());
                return purchaseResultUnknown(lease, runId, error.getMessage());
            }
            String message = error.getMessage() == null ? "采购单创建失败" : error.getMessage();
            recordGuardTrace(userId, conversationId, runId, "confirmation_direct", call, guardCheckResult,
                    guardRuntime, guardCheckResult != null, false, "FAILED", null, Map.of());
            return reportPurchaseFailure(lease, userId, conversationId, runId, call, draft, request, message,
                    writeConfig, writeCheckpoint, guardRuntime == null ? Map.of() : guardState(guardRuntime));
        } catch (IllegalArgumentException error) {
            String message = error.getMessage() == null ? "采购参数不正确" : error.getMessage();
            recordGuardTrace(userId, conversationId, runId, "confirmation_direct", call, guardCheckResult,
                    guardRuntime, guardCheckResult != null, false, "FAILED", null, Map.of());
            return reportPurchaseFailure(lease, userId, conversationId, runId, call, draft, request, message,
                    writeConfig, writeCheckpoint, guardRuntime == null ? Map.of() : guardState(guardRuntime));
        } catch (RuntimeException error) {
            log.error("采购单创建结果未知 conversationId={} callId={}", conversationId, call.id(), error);
            recordGuardTrace(userId, conversationId, runId, "confirmation_direct", call, guardCheckResult,
                    guardRuntime, guardCheckResult != null, false, "RESULT_UNKNOWN", true, Map.of());
            return purchaseResultUnknown(lease, runId, "采购单创建结果尚未确认，请重试确认或查询执行结果");
        }
        if (detail == null) {
            BizOperationReceipt recovered = findReceipt(userId, operationKey);
            if (recovered != null) {
                return completePurchaseFromReceipt(lease, userId, conversationId, runId, call, draft,
                        recovered, operationKey, request, guardCheckResult, guardRuntime, writeConfig, writeCheckpoint);
            }
            recordGuardTrace(userId, conversationId, runId, "confirmation_direct", call, guardCheckResult,
                    guardRuntime, guardCheckResult != null, false, "RESULT_UNKNOWN", true, Map.of());
            return purchaseResultUnknown(lease, runId, "采购单创建结果尚未确认，请重试确认或查询执行结果");
        }
        Map<String, Object> finalParams = finalParamsOfDetail(detail);
        Map<String, Object> responseGuardState = Map.of();
        if (processGuard != null && guardRuntime != null) {
            // 业务创建成功后才消费预算满时临时凭证，避免确认前丢失导致重复补规则；
            // 与最终 Tool Response 合并为一次 Checkpoint 更新，避免真实图更新后旧 Checkpoint ID 失效。
            processGuard.consumeTemp(guardRuntime, PURCHASE_CREATE_TOOL, guardArgs);
            responseGuardState = guardState(guardRuntime);
        }
        try {
            writePurchaseCreatedResult(userId, conversationId, runId, writeConfig, writeCheckpoint, call,
                    draft, String.valueOf(detail.getPurchaseOrderId()), detail.getPurchaseNo(), detail.getStatus(),
                    finalParams, request.userNote(), responseGuardState);
        } catch (Exception error) {
            log.error("采购单已创建但 AI 确认写入失败 conversationId={} callId={} orderNo={}",
                    conversationId, call.id(), detail.getPurchaseNo(), error);
            recordGuardTrace(userId, conversationId, runId, "confirmation_direct", call, guardCheckResult,
                    guardRuntime, guardCheckResult != null, true, "CREATED_CHECKPOINT_FAILED", null,
                    Map.of("orderNo", String.valueOf(detail.getPurchaseNo())));
            lease.release();
            return purchaseCreatedPendingOutcome(runId, String.valueOf(detail.getPurchaseOrderId()),
                    detail.getPurchaseNo(), detail.getStatus());
        }
        recordGuardTrace(userId, conversationId, runId, "confirmation_direct", call, guardCheckResult,
                guardRuntime, guardCheckResult != null, true, "CREATED", null,
                Map.of("orderNo", String.valueOf(detail.getPurchaseNo())));
        return new PurchaseConfirmOutcome(runId, new PurchaseDraftConfirmResponse(
                OUTCOME_CONFIRMED, CONFIRMATION_RESOLVED, false,
                String.valueOf(detail.getPurchaseOrderId()), detail.getPurchaseNo(), detail.getStatus(),
                "采购单已创建"), lease.startRun(), lease::release);
    }

    /** 已有成功回执时，只要本次请求携带参数就必须与首次创建参数一致。 */
    private void validateReceiptParams(BizOperationReceipt receipt, String operationKey,
                                       PurchaseDraftConfirmRequest request) {
        if (request.params() == null) {
            return;
        }
        PurchaseOrderCreateDto current = toPurchaseCreateDto(request.params(), operationKey);
        if (!PurchaseOrderRequestFingerprint.sha256(current).equals(receipt.getRequestHash())) {
            throw new BizException(ErrorCode.DATA_DUPLICATE.getCode(),
                    "确认参数与已创建采购单不一致，请刷新会话查看真实结果");
        }
    }

    /** 依赖临时不可用或可重试冲突：不写失败结果，交给前端重试/查询。 */
    private PurchaseConfirmOutcome purchaseResultUnknown(ConfirmationLease lease, String runId, String message) {
        lease.release();
        return new PurchaseConfirmOutcome(runId, new PurchaseDraftConfirmResponse(
                OUTCOME_RESULT_UNKNOWN, CONFIRMATION_PENDING, false, null, null, null,
                message == null || message.isBlank() ? "采购单创建结果尚未确认，请重试确认或查询执行结果" : message),
                null, null);
    }

    /** 是否属于不确定/可重试的业务异常，按错误码判断，不依赖中文文案匹配。 */
    private boolean isRetryableBusinessFailure(BizException error) {
        return error.getCode() == ErrorCode.OPERATION_IN_PROGRESS.getCode()
                || error.getCode() == ErrorCode.DATA_DUPLICATE.getCode();
    }

    /** 已有采购回执时直接使用真实结果恢复确认，不再调用采购创建；携带参数时校验一致性。 */
    private PurchaseConfirmOutcome completePurchaseFromReceipt(ConfirmationLease lease, long userId,
                                                              long conversationId, String runId,
                                                              AssistantMessage.ToolCall call,
                                                              Map<String, Object> draft,
                                                              BizOperationReceipt receipt, String operationKey,
                                                              PurchaseDraftConfirmRequest request,
                                                              ProcessGuardResult guardResult,
                                                              ProcessKnowledgeRuntime guardRuntime,
                                                              RunnableConfig writeConfig,
                                                              Checkpoint writeCheckpoint)
            throws Exception {
        validateReceiptParams(receipt, operationKey, request);
        Map<String, Object> finalParams = resolveFinalParamsOfReceipt(receipt);
        ProcessGuardResult traceResult = guardResult;
        boolean guardChecked = guardResult != null;
        Map<String, Object> traceExtra = Map.of("orderNo", String.valueOf(receipt.getBusinessNo()),
                "recoveredReceipt", true);
        if (processGuard != null && guardRuntime != null) {
            // 业务已成功（无论上次 Checkpoint 是否写成功），恢复确认时清理预算满临时凭证。
            processGuard.consumeTemp(guardRuntime, PURCHASE_CREATE_TOOL, parseArguments(call.arguments()));
        }
        Map<String, Object> responseGuardState = guardRuntime == null ? Map.of() : guardState(guardRuntime);
        try {
            writePurchaseCreatedResult(userId, conversationId, runId, writeConfig, writeCheckpoint, call,
                    draft, receipt.getBusinessId(), receipt.getBusinessNo(), orderStatusOf(receipt),
                    finalParams, request.userNote(), responseGuardState);
        } catch (Exception error) {
            log.error("采购单已存在但 AI 确认写入失败 conversationId={} callId={} orderNo={}",
                    conversationId, call.id(), receipt.getBusinessNo(), error);
            recordGuardTrace(userId, conversationId, runId, "confirmation_recovery", call, traceResult,
                    guardRuntime, guardChecked, true, "RECOVERED_CHECKPOINT_FAILED", null, traceExtra);
            lease.release();
            return purchaseCreatedPendingOutcome(runId, receipt.getBusinessId(), receipt.getBusinessNo(),
                    orderStatusOf(receipt));
        }
        recordGuardTrace(userId, conversationId, runId, "confirmation_recovery", call, traceResult,
                guardRuntime, guardChecked, true, "RECOVERED_RECEIPT", null, traceExtra);
        return new PurchaseConfirmOutcome(runId, new PurchaseDraftConfirmResponse(
                OUTCOME_CONFIRMED, CONFIRMATION_RESOLVED, false,
                receipt.getBusinessId(), receipt.getBusinessNo(), orderStatusOf(receipt),
                "已复用已有采购单继续确认"), lease.startRun(), lease::release);
    }

    /** 业务已成功但 Checkpoint 写入失败：返回真实单号并允许继续确认。 */
    private PurchaseConfirmOutcome purchaseCreatedPendingOutcome(String runId, String orderId, String orderNo,
                                                                 String orderStatus) {
        return new PurchaseConfirmOutcome(runId, new PurchaseDraftConfirmResponse(
                OUTCOME_PENDING_CONFIRMATION, CONFIRMATION_PENDING, false,
                orderId, orderNo, orderStatus,
                "采购单已创建，但 AI 确认尚未完成，请继续确认"), null, null);
    }

    /** 明确业务失败：向模型写入失败工具结果并继续运行。 */
    private PurchaseConfirmOutcome reportPurchaseFailure(ConfirmationLease lease, long userId,
                                                         long conversationId, String runId,
                                                         AssistantMessage.ToolCall call,
                                                         Map<String, Object> draft,
                                                         PurchaseDraftConfirmRequest request,
                                                         String errorMessage, RunnableConfig writeConfig,
                                                         Checkpoint writeCheckpoint,
                                                         Map<String, Object> extraState) throws Exception {
        Map<String, Object> finalParams = null;
        try {
            finalParams = OrderParams.sanitize(request.params(), OrderTypeProfile.PURCHASE);
        } catch (RuntimeException ignored) {
            // 参数异常时可以不附带被拒参数，只把失败原因交回模型。
        }
        PurchaseDraftReceipt receipt = new PurchaseDraftReceipt("failed", null, null, null, errorMessage,
                finalParams, null, List.of(), null, null);
        writeDraftConfirmation(userId, conversationId, runId, writeConfig, writeCheckpoint, call,
                draft, receipt, ACTION_CREATE, extraState);
        return new PurchaseConfirmOutcome(runId, new PurchaseDraftConfirmResponse(
                OUTCOME_FAILED_REPORTED, CONFIRMATION_RESOLVED, false, null, null, null,
                errorMessage), lease.startRun(), lease::release);
    }

    /** 写入创建成功的 Tool Response：按真实参数与原始草稿差异区分 created/edited。 */
    private void writePurchaseCreatedResult(long userId, long conversationId, String runId, RunnableConfig config,
                                            Checkpoint checkpoint, AssistantMessage.ToolCall call,
                                            Map<String, Object> draft, String orderId, String orderNo,
                                            String orderStatus, Map<String, Object> finalParams,
                                            String userNote, Map<String, Object> extraState) throws Exception {
        Map<String, Object> baseline = purchaseBaseline(draft, finalParams);
        Map<String, Object> actual = OrderParams.sanitize(finalParams, OrderTypeProfile.PURCHASE);
        boolean changed = actual != null && (baseline == null
                || !OrderParams.diff(baseline, actual, OrderTypeProfile.PURCHASE).isEmpty());
        // 快照缺失时退回 created 文本，避免 editedText 因缺少最终参数反复抛错无法恢复。
        boolean edited = actual != null
                && (changed || (userNote != null && !userNote.isBlank()));
        PurchaseDraftReceipt receipt = new PurchaseDraftReceipt(
                edited ? "edited" : "created", orderNo, orderId, orderStatus, null,
                edited ? actual : null, edited ? userNote : null, List.of(), null,
                edited ? baseline : null);
        writeDraftConfirmation(userId, conversationId, runId, config, checkpoint, call,
                baseline == null ? draft : baseline, receipt,
                ACTION_CREATE, extraState);
    }

    /** 统一写 Tool Response 与展示记录。 */
    private void writeDraftConfirmation(long userId, long conversationId, String runId, RunnableConfig config,
                                        Checkpoint checkpoint, AssistantMessage.ToolCall call,
                                        Map<String, Object> draft, PurchaseDraftReceipt receipt,
                                        String action) throws Exception {
        writeDraftConfirmation(userId, conversationId, runId, config, checkpoint, call, draft, receipt, action,
                Map.of());
    }

    private void writeDraftConfirmation(long userId, long conversationId, String runId, RunnableConfig config,
                                        Checkpoint checkpoint, AssistantMessage.ToolCall call,
                                        Map<String, Object> draft, PurchaseDraftReceipt receipt,
                                        String action, Map<String, Object> extraState) throws Exception {
        OrderConfirmationStrategy strategy = strategyOf(call.name());
        OrderDraftConfirmation confirmation = strategy.draftConfirmation(receipt, action, draft);
        String modelResult = OrderConfirmationTexts.draftText(confirmation, mapper);
        Map<String, Object> displayRecord = OrderConfirmationTexts.draftRecord(confirmation);
        writeToolResponse(config, checkpoint, call, modelResult, extraState);
        recordResult(userId, conversationId, runId, call, displayRecord);
    }

    /** 仅在模型缺价且落库价匹配创建时的供货价时补齐比较基线，不覆盖模型明确指定的价格。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> purchaseBaseline(Map<String, Object> draft, Map<String, Object> finalParams) {
        Map<String, Object> baseline = OrderParams.sanitize(draft, OrderTypeProfile.PURCHASE);
        if (baseline == null || finalParams == null || !(finalParams.get("items") instanceof List<?> lines)) {
            return baseline;
        }
        Map<String, Object> defaults = new LinkedHashMap<>();
        for (Object raw : lines) {
            if (raw instanceof Map<?, ?> line && Boolean.TRUE.equals(line.get("matchesLatestPrice"))) {
                defaults.put(String.valueOf(line.get("productId")), line.get("unitPrice"));
            }
        }
        // sanitize 生成独立、可写的明细副本，不修改原始工具参数。
        for (Map<String, Object> line : (List<Map<String, Object>>) baseline.get("items")) {
            line.putIfAbsent("unitPrice", defaults.get(String.valueOf(line.get("productId"))));
        }
        return baseline;
    }

    /** 先校验请求字段和格式，再交给采购模块执行实际业务校验。 */
    private PurchaseOrderCreateDto toPurchaseCreateDto(Map<String, Object> params, String operationKey) {
        if (params == null) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "缺少采购参数");
        }
        PurchaseOrderCreateDto dto = new PurchaseOrderCreateDto();
        dto.setIdempotencyKey(operationKey);
        dto.setSupplierId(requiredText(params, "supplierId", "供应商ID"));
        dto.setWarehouseId(requiredText(params, "warehouseId", "入库仓库ID"));
        dto.setExpectedArrivalDate(optionalDate(params.get("expectedArrivalDate")));
        dto.setRemark(optionalText(params.get("remark")));
        if (!(params.get("items") instanceof List<?> lines) || lines.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "采购明细不能为空");
        }
        List<PurchaseOrderItemDto> items = new ArrayList<>();
        for (Object raw : lines) {
            if (!(raw instanceof Map<?, ?> line)) {
                throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "采购明细格式错误");
            }
            @SuppressWarnings("unchecked")
            Map<String, Object> itemMap = (Map<String, Object>) line;
            PurchaseOrderItemDto item = new PurchaseOrderItemDto();
            item.setSupplierProductId(requiredText(itemMap, "supplierProductId", "供应商供货产品ID"));
            item.setProductId(requiredText(itemMap, "productId", "产品ID"));
            item.setQuantityPrecision(optionalInt(itemMap.get("quantityPrecision"), 0, "数量精度"));
            item.setQuantity(requiredDecimal(itemMap.get("quantity"), "采购数量"));
            item.setUnitPrice(requiredDecimal(itemMap.get("unitPrice"), "采购单价"));
            item.setRemark(optionalText(itemMap.get("remark")));
            items.add(item);
        }
        dto.setItems(items);
        return dto;
    }

    /** 读取必填文本。 */
    private String requiredText(Map<String, Object> values, String field, String label) {
        Object value = values.get(field);
        String text = value == null ? "" : String.valueOf(value).trim();
        if (text.isEmpty()) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), label + "不能为空");
        }
        IdUtil.parseRequiredLongId(text, label);
        return text;
    }

    /** 读取可选文本，空白统一转 null。 */
    private String optionalText(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim();
        return text.isEmpty() ? null : text;
    }

    /** 解析可选日期，格式错误按参数异常处理。 */
    private LocalDate optionalDate(Object value) {
        String text = optionalText(value);
        if (text == null) {
            return null;
        }
        try {
            return LocalDate.parse(text);
        } catch (RuntimeException error) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), "预计到货日期格式应为 yyyy-MM-dd");
        }
    }

    /** 解析整数参数，缺失时使用默认值。 */
    private int optionalInt(Object value, int defaultValue, String label) {
        if (value == null || String.valueOf(value).isBlank()) {
            return defaultValue;
        }
        try {
            return new BigDecimal(String.valueOf(value).trim()).intValueExact();
        } catch (RuntimeException error) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), label + "必须是整数");
        }
    }

    /** 读取必填数字参数。 */
    private BigDecimal requiredDecimal(Object value, String label) {
        if (value == null || String.valueOf(value).isBlank()) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), label + "不能为空");
        }
        try {
            return new BigDecimal(String.valueOf(value).trim());
        } catch (NumberFormatException error) {
            throw new BizException(ErrorCode.PARAM_ERROR.getCode(), label + "格式不正确");
        }
    }

    /** 从采购详情构造实际落库参数快照，字段结构与采购草稿参数一致。 */
    private Map<String, Object> finalParamsOfDetail(PurchaseOrderDetailVo detail) {
        if (detail == null) {
            return null;
        }
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("supplierId", String.valueOf(detail.getSupplierId()));
        result.put("warehouseId", String.valueOf(detail.getWarehouseId()));
        result.put("expectedArrivalDate",
                detail.getExpectedArrivalDate() == null ? null : detail.getExpectedArrivalDate().toString());
        result.put("remark", optionalText(detail.getRemark()));
        List<Map<String, Object>> items = new ArrayList<>();
        if (detail.getItems() != null) {
            for (PurchaseOrderItemVo item : detail.getItems()) {
                Map<String, Object> line = new LinkedHashMap<>();
                line.put("productId", String.valueOf(item.getProductId()));
                line.put("quantity", item.getQuantity());
                line.put("unitPrice", item.getUnitPrice());
                if (item.isMatchesLatestPrice()) {
                    line.put("matchesLatestPrice", true);
                }
                line.put("remark", optionalText(item.getRemark()));
                items.add(line);
            }
        }
        result.put("items", items);
        return result;
    }

    /** 优先读取回执参数快照；快照缺失时回退读取订单详情，避免已创建单无法继续确认。 */
    private Map<String, Object> resolveFinalParamsOfReceipt(BizOperationReceipt receipt) {
        Map<String, Object> finalParams = finalParamsOfReceipt(receipt);
        if (finalParams != null || receipt == null || receipt.getBusinessId() == null) {
            return finalParams;
        }
        try {
            PurchaseOrderDetailVo detail = purchaseOrders.getDetail(
                    IdUtil.parseRequiredLongId(receipt.getBusinessId(), "采购单ID"));
            return finalParamsOfDetail(detail);
        } catch (RuntimeException error) {
            log.warn("采购执行回执参数缺失且订单详情读取失败 receiptId={}", receipt.getId(), error);
            return null;
        }
    }

    /** 从持久化回执的 execution_result 中读取真实参数快照。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> finalParamsOfReceipt(BizOperationReceipt receipt) {
        if (receipt.getExecutionResult() == null || receipt.getExecutionResult().isBlank()) {
            return null;
        }
        try {
            JsonNode root = mapper.readTree(receipt.getExecutionResult());
            JsonNode node = root.path("finalParams");
            if (node.isMissingNode() || node.isNull() || !node.isObject()) {
                return null;
            }
            return mapper.convertValue(node, Map.class);
        } catch (Exception error) {
            log.warn("采购执行回执参数解析失败 receiptId={}", receipt.getId(), error);
            return null;
        }
    }

    /** 从回执里读取订单状态；缺失时返回 null。 */
    private String orderStatusOf(BizOperationReceipt receipt) {
        if (receipt == null || receipt.getExecutionResult() == null || receipt.getExecutionResult().isBlank()) {
            return null;
        }
        try {
            JsonNode node = mapper.readTree(receipt.getExecutionResult()).path("orderStatus");
            return node.isMissingNode() || node.isNull() ? null : node.asText();
        } catch (Exception error) {
            return null;
        }
    }

    /** 校验当前用户拥有采购创建权限，避免绕过原采购 Controller 的权限检查。 */
    private void requirePurchaseCreatePermission(long userId) {
        var user = users.findByUserId(userId);
        var permissions = PermissionCodes.of(user);
        if (user == null || (!permissions.contains("*") && !permissions.contains("purchase:create"))) {
            throw new BizException(ErrorCode.FORBIDDEN.getCode(), "当前用户没有采购创建权限");
        }
    }

    /** 在锁内读取尚未回答的采购创建工具调用；已推进或非待确认时返回 null。 */
    private AssistantMessage.ToolCall pendingPurchaseCreateCall(Checkpoint checkpoint, String toolCallId) {
        if (checkpoint.getNextNodeId() == null || !checkpoint.getNextNodeId().startsWith(HITL_NODE_PREFIX)) {
            return null;
        }
        Object rawMessages = checkpoint.getState().get("messages");
        if (!(rawMessages instanceof List<?> messages) || messages.isEmpty()
                || !(messages.getLast() instanceof AssistantMessage assistant)) {
            return null;
        }
        return assistant.getToolCalls().stream()
                .filter(call -> call.id().equals(toolCallId) && PURCHASE_CREATE_TOOL.equals(call.name()))
                .findFirst()
                .orElse(null);
    }

    /** 查找检查点里针对某次工具调用的 Tool Response 文本。 */
    private String responseTextOf(Checkpoint checkpoint, String toolCallId) {
        Object rawMessages = checkpoint.getState().get("messages");
        if (!(rawMessages instanceof List<?> messages)) {
            return null;
        }
        for (Object message : messages) {
            if (!(message instanceof ToolResponseMessage response)) {
                continue;
            }
            for (ToolResponseMessage.ToolResponse item : response.getResponses()) {
                if (item.id().equals(toolCallId)) {
                    return item.responseData();
                }
            }
        }
        return null;
    }

    /** 识别 Tool Response 的结构化结果类型；来自固定生成模板与作废固定文案，避免模糊文本误判。 */
    private ResponseKind responseKindOf(String responseText) {
        if (responseText == null) {
            return ResponseKind.UNKNOWN;
        }
        // 固定结果前缀优先，避免用户备注/原因里出现取消提示文字时误判为作废。
        if (CREATED_PREFIXES.stream().anyMatch(responseText::startsWith)) {
            return ResponseKind.CREATED;
        }
        if (responseText.startsWith(FAILED_PREFIX)) {
            return ResponseKind.FAILED;
        }
        if (responseText.startsWith(REJECTED_PREFIX)) {
            return ResponseKind.REJECTED;
        }
        if (CANCELLED_PREFIXES.stream().anyMatch(responseText::startsWith)) {
            return ResponseKind.CANCELLED;
        }
        return ResponseKind.UNKNOWN;
    }

    /** 判断 AI 确认状态：响应已写则按结果类型归类，仍在待确认节点则 PENDING，否则已失效。 */
    private String confirmationStatusOf(Checkpoint checkpoint, String toolCallId, boolean executed) {
        String responseText = responseTextOf(checkpoint, toolCallId);
        if (responseText != null) {
            ResponseKind kind = responseKindOf(responseText);
            if (kind == ResponseKind.CANCELLED) {
                return CONFIRMATION_CANCELLED;
            }
            if (executed) {
                return kind == ResponseKind.FAILED || kind == ResponseKind.REJECTED
                        ? CONFIRMATION_UNKNOWN : CONFIRMATION_RESOLVED;
            }
            return switch (kind) {
                case FAILED -> CONFIRMATION_FAILED;
                case REJECTED -> CONFIRMATION_REJECTED;
                default -> CONFIRMATION_UNKNOWN;
            };
        }
        if (pendingPurchaseCreateCall(checkpoint, toolCallId) != null) {
            return CONFIRMATION_PENDING;
        }
        return CONFIRMATION_EXPIRED;
    }

    /** 草稿与动作共用同一套锁内恢复流程。 */
    private ResumedRun resolve(long userId, long conversationId, String toolCallId, Object receipt,
                               boolean draft) throws Exception {
        requireAccess(userId, conversationId);
        RunnableConfig config = configOf(userId, conversationId);
        Checkpoint checkpoint = saver.get(config)
                .orElseThrow(ConfirmationExpiredException::new);
        AssistantMessage.ToolCall pendingCall = requirePendingCall(checkpoint, toolCallId);
        OrderConfirmationStrategy strategy = strategyOf(pendingCall.name());
        String action = OrderToolNames.actionOf(pendingCall.name());
        if (draft && ACTION_CREATE.equals(action) && "PURCHASE".equals(strategy.orderType())) {
            throw new BizException(ErrorCode.STATUS_INVALID.getCode(),
                    "采购单确认方式已更新，请刷新页面后重新确认");
        }
        requireAllowedStatus(action, statusOf(receipt), draft);

        String runId = runs.currentRunIdForUser(userId, conversationId);
        if (runId == null) {
            runId = UUID.randomUUID().toString();
        }
        String resumedRunId = runId;
        String receiptStatus = statusOf(receipt);
        boolean executedAction = !"rejected".equals(receiptStatus) && !"failed".equals(receiptStatus);
        Flux<NodeOutput> outputs = runs.resumeAfterConfirmation(userId, conversationId, runId,
                (runConfig, lockedCheckpoint) -> {
                    AssistantMessage.ToolCall call = requirePendingCall(lockedCheckpoint, toolCallId);
                    Map<String, Object> toolDraft = draft ? parseArguments(call.arguments()) : Map.of();
                    // 用户改动以卡片打开时的参数为基线；旧回执没有基线时退回模型参数。
                    Map<String, Object> baseline = draft ? originalParamsOf(receipt, toolDraft) : Map.of();
                    String modelResult;
                    Map<String, Object> displayRecord;
                    if (draft) {
                        OrderDraftConfirmation confirmation = strategy.draftConfirmation(receipt, action,
                                baseline);
                        modelResult = OrderConfirmationTexts.draftText(confirmation, mapper);
                        displayRecord = OrderConfirmationTexts.draftRecord(confirmation);
                    } else {
                        OrderActionConfirmation confirmation = strategy.actionConfirmation(receipt, action);
                        modelResult = OrderConfirmationTexts.actionText(confirmation, mapper);
                        displayRecord = OrderConfirmationTexts.actionRecord(confirmation);
                    }
                    Map<String, Object> guardState = Map.of();
                    if (processGuard != null && executedAction) {
                        Map<String, Object> callArgs = parseArguments(call.arguments());
                        ProcessKnowledgeRuntime runtime = processGuard.runtimeFromState(
                                lockedCheckpoint.getState(), mapper);
                        ProcessGuardResult guardResult = processGuard.check(call.name(), callArgs, runtime,
                                resumedRunId);
                        if (!guardResult.allowed()) {
                            recordGuardTrace(userId, conversationId, resumedRunId, "confirmation_recovery", call,
                                    guardResult, runtime, true, executedAction,
                                    guardResult.content() != null && !guardResult.content().isBlank()
                                            ? "COMPLETED_RULES_UPDATED" : "COMPLETED_RULES_UNAVAILABLE",
                                    null, Map.of());
                            // 前端已完成业务写入后人工确认恢复：规则版本变化时不能谎报“未执行”，
                            // 保留真实回执并附带最新操作规则，要求模型在后续操作前重新阅读。
                            String combined;
                            if (guardResult.content() != null && !guardResult.content().isBlank()) {
                                combined = modelResult
                                        + "\n\n本次业务操作已由人工确认并完成，但操作流程规则已更新或补充，"
                                        + "请先阅读以下最新规则，再继续后续操作。\n" + guardResult.content();
                            } else {
                                // 规则目录/绑定异常时 Guard message 含“尚未执行”语义，不能拼接到已完成回执后造成矛盾。
                                combined = modelResult
                                        + "\n\n本次业务操作已由人工确认并完成，但当前暂时无法核实或提供操作流程规则，"
                                        + "请稍后重试核实，切勿重复执行业务。";
                            }
                            writeToolResponse(runConfig, lockedCheckpoint, call, combined, guardState(runtime));
                            recordResult(userId, conversationId, resumedRunId, call, displayRecord);
                            return;
                        }
                        processGuard.consumeTemp(runtime, call.name(), callArgs);
                        guardState = guardState(runtime);
                        recordGuardTrace(userId, conversationId, resumedRunId, "confirmation_recovery", call,
                                guardResult, runtime, true, executedAction, "COMPLETED", null, Map.of());
                    }
                    writeToolResponse(runConfig, lockedCheckpoint, call, modelResult, guardState);
                    recordResult(userId, conversationId, resumedRunId, call, displayRecord);
                });
        return new ResumedRun(runId, outputs);
    }

    /** 把给模型的结论文本写入检查点，并返回 Latest Checkpoint 标识的新配置。 */
    private RunnableConfig writeToolResponse(RunnableConfig config, Checkpoint checkpoint,
                                             AssistantMessage.ToolCall call, String modelResult) throws Exception {
        return writeToolResponse(config, checkpoint, call, modelResult, Map.of());
    }

    private RunnableConfig writeToolResponse(RunnableConfig config, Checkpoint checkpoint,
                                             AssistantMessage.ToolCall call, String modelResult,
                                             Map<String, Object> extraState) throws Exception {
        ToolResponseMessage response = ToolResponseMessage.builder()
                .responses(List.of(new ToolResponseMessage.ToolResponse(call.id(), call.name(), modelResult)))
                .build();
        Map<String, Object> update = new LinkedHashMap<>();
        update.put("messages", List.of(response));
        if (extraState != null && !extraState.isEmpty()) {
            update.putAll(extraState);
        }
        // CompiledGraph.updateState 会生成新 Checkpoint ID；返回的新配置供同一确认流程后续写入复用，
        // 避免仍用旧 ID 更新导致真实 RedisSaver 报 Missing Checkpoint。
        return agent.getAndCompileGraph().updateState(
                RunnableConfig.builder(config).checkPointId(checkpoint.getId()).build(), update);
    }

    private Map<String, Object> guardState(ProcessKnowledgeRuntime runtime) {
        Map<String, Object> state = new LinkedHashMap<>();
        state.put(ProcessKnowledgeRuntime.STATE_KEY, runtime.stateContextMap());
        state.put(ProcessKnowledgeRuntime.GUARD_TEMP_STATE_KEY, runtime.guardTempStateMap());
        return state;
    }

    private RunnableConfig persistGuardState(RunnableConfig config, Checkpoint checkpoint,
                                             ProcessKnowledgeRuntime runtime) throws Exception {
        return agent.getAndCompileGraph().updateState(
                RunnableConfig.builder(config).checkPointId(checkpoint.getId()).build(),
                guardState(runtime));
    }

    /** 按最新配置读取更新后的 Checkpoint；读取失败时退回原快照避免空指针。 */
    private Checkpoint latestCheckpoint(RunnableConfig updatedConfig, Checkpoint fallback) {
        if (updatedConfig == null) {
            return fallback;
        }
        return saver.get(updatedConfig).orElse(fallback);
    }

    /** 保存一条工具结果，供历史卡片展示；失败不影响已经完成的确认。 */
    private void recordResult(long userId, long conversationId, String runId,
                              AssistantMessage.ToolCall call, Map<String, Object> displayRecord) {
        try {
            Map<String, Object> content = new LinkedHashMap<>();
            content.put("callId", call.id());
            content.put("name", call.name());
            content.put("action", OrderToolNames.actionOf(call.name()));
            String orderType = OrderToolNames.orderTypeOf(call.name());
            if (orderType != null) {
                content.put("orderType", orderType);
            }
            Object returnType = displayRecord.get("returnType");
            if (returnType instanceof String value && !value.isBlank()) {
                content.put("returnType", value);
            }
            content.put("result", mapper.writeValueAsString(displayRecord));
            messages.append(new AiMessage()
                    .setUserId(userId)
                    .setConversationId(conversationId)
                    .setRequestId(runId)
                    .setMessageKey(runId + ":tool-result:" + call.id())
                    .setRole("assistant")
                    .setKind("TOOL_RESULT")
                    .setContent(mapper.writeValueAsString(content)));
        } catch (Exception error) {
            log.warn("单据确认记录写入失败 runId={} callId={}", runId, call.id(), error);
        }
    }

    /** 用户改动以卡片打开时的参数为基线；旧回执没有基线时退回模型参数。 */
    private Map<String, Object> originalParamsOf(Object receipt, Map<String, Object> fallback) {
        if (receipt instanceof OrderReceipt value && value.originalParams() != null) {
            return value.originalParams();
        }
        return fallback;
    }

    /** 按工具名选择策略。 */
    private OrderConfirmationStrategy strategyOf(String toolName) {
        return strategies.stream()
                .filter(strategy -> strategy.supports(toolName))
                .findFirst()
                .orElseThrow(() -> new IllegalArgumentException("不支持的确认工具：" + toolName));
    }

    /** 读取回执里的处置状态。 */
    private String statusOf(Object receipt) {
        if (!(receipt instanceof OrderReceipt value)) {
            throw new IllegalArgumentException("不支持的确认回执");
        }
        return value.status();
    }

    /** 校验处置状态与工具动作是否匹配。 */
    private void requireAllowedStatus(String action, String status, boolean draft) {
        if (status == null) {
            throw new IllegalArgumentException("请提供处置结果");
        }
        boolean allowed = switch (action) {
            case ACTION_CREATE -> draft && CREATE_STATUSES.contains(status);
            case ACTION_UPDATE -> draft && UPDATE_STATUSES.contains(status);
            case ACTION_SUBMIT -> !draft && SUBMIT_STATUSES.contains(status);
            case ACTION_CANCEL -> !draft && CANCEL_STATUSES.contains(status);
            default -> false;
        };
        if (!allowed) {
            throw new IllegalArgumentException("处置状态与工具动作不匹配：" + status);
        }
    }

    /** 读取待确认的工具调用；检查点已推进或编号不匹配时视为确认失效。 */
    private AssistantMessage.ToolCall requirePendingCall(Checkpoint checkpoint, String toolCallId) {
        if (checkpoint.getNextNodeId() == null || !checkpoint.getNextNodeId().startsWith(HITL_NODE_PREFIX)) {
            throw new ConfirmationExpiredException();
        }
        Object rawMessages = checkpoint.getState().get("messages");
        if (!(rawMessages instanceof List<?> messages) || messages.isEmpty()
                || !(messages.getLast() instanceof AssistantMessage assistant)) {
            throw new ConfirmationExpiredException();
        }
        return assistant.getToolCalls().stream()
                .filter(item -> item.id().equals(toolCallId))
                .findFirst()
                .orElseThrow(ConfirmationExpiredException::new);
    }

    /** 解析模型生成的工具参数；兼容框架包一层 request 的结构。 */
    @SuppressWarnings("unchecked")
    private Map<String, Object> parseArguments(String raw) {
        if (raw == null || raw.isBlank()) {
            return Map.of();
        }
        try {
            var root = mapper.readTree(raw);
            var node = root != null && root.isObject() && root.path("request").isObject()
                    ? root.path("request") : root;
            if (node == null || !node.isObject()) {
                return Map.of();
            }
            return mapper.convertValue(node, Map.class);
        } catch (Exception error) {
            log.warn("确认参数解析失败 raw={}", raw, error);
            return Map.of();
        }
    }

    /** 校验会话归属与 AI 使用权限。 */
    private void requireAccess(long userId, long conversationId) {
        if (conversations.selectOwned(conversationId, userId) == null) {
            throw new IllegalArgumentException("会话不存在或无权访问");
        }
        var user = users.findByUserId(userId);
        var permissions = PermissionCodes.of(user);
        if (user == null || (!permissions.contains("*") && !permissions.contains("ai:assistant:use"))) {
            throw new IllegalStateException("当前用户无 AI 使用权限");
        }
    }

    /** 组装与主智能体一致的运行配置。 */
    private RunnableConfig configOf(long userId, long conversationId) {
        String businessDate = LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();
        return RunnableConfig.builder().threadId("main:" + userId + ":" + conversationId)
                .addMetadata("businessDate", businessDate)
                .addMetadata(AgentToolContext.TRUSTED_CONTEXT,
                        new AgentToolContext(userId, conversationId, businessDate))
                .build();
    }

    /**
     * 记录确认直写/确认恢复路径的 PROCESS_GUARD Trace。
     * <p>executed 表示业务实际执行结果而非门禁阶段状态；恢复路径业务已完成时必须为 true，
     * 不能因门禁规则更新或目录暂不可用而谎报未执行。每次确认只记录一次，避免重复。</p>
     */
    private void recordGuardTrace(long userId, long conversationId, String runId, String stage,
                                  AssistantMessage.ToolCall call, ProcessGuardResult result,
                                  ProcessKnowledgeRuntime runtime, boolean guardChecked,
                                  boolean executed, String outcome, Boolean uncertain,
                                  Map<String, Object> extra) {
        if (traceMapper == null) {
            return;
        }
        try {
            Map<String, Object> trace = new LinkedHashMap<>();
            trace.put("trigger", "confirmation_guard");
            trace.put("stage", stage);
            trace.put("toolName", call == null ? null : call.name());
            trace.put("guardChecked", guardChecked);
            if (result == null) {
                trace.put("processCode", null);
                trace.put("operationCode", null);
                trace.put("allowed", null);
                trace.put("status", "NOT_CHECKED");
                trace.put("temporaryProvided", false);
                trace.put("admittedIds", List.of());
                trace.put("contentTokens", 0);
                trace.put("warnings", List.of());
            } else {
                trace.put("processCode", result.processCode());
                trace.put("operationCode", result.operationCode());
                trace.put("allowed", result.allowed());
                trace.put("status", result.status());
                trace.put("temporaryProvided", result.temporaryProvided());
                trace.put("admittedIds", result.admittedRules().stream()
                        .map(com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge::id).toList());
                trace.put("contentTokens", TokenEstimator.estimate(result.content()));
                trace.put("warnings", result.warnings());
            }
            trace.put("executed", executed);
            trace.put("outcome", outcome);
            if (uncertain != null) {
                trace.put("uncertain", uncertain);
            }
            if (extra != null && !extra.isEmpty()) {
                trace.putAll(extra);
            }
            String agentType = runtime == null ? ProcessKnowledgeRuntime.AGENT_MAIN : runtime.agentType();
            new AiAgentTraceRecorder(traceMapper, mapper,
                    new AiAgentTraceRecorder.Scope(userId, conversationId, runId, agentType))
                    .record("PROCESS_GUARD", trace);
        } catch (RuntimeException error) {
            log.warn("确认流程门禁轨迹记录失败 stage={} errorType={}", stage, error.getClass().getSimpleName());
        }
    }
}
