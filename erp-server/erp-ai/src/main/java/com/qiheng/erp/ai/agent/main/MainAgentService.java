package com.qiheng.erp.ai.agent.main;

import com.alibaba.cloud.ai.graph.NodeOutput;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallRequest;
import com.alibaba.cloud.ai.graph.checkpoint.Checkpoint;
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisSaver;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import com.alibaba.cloud.ai.graph.exception.GraphRunnerException;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiConversationMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.business.conversation.ConversationExecutionLock;
import com.qiheng.erp.ai.business.conversation.ConversationMessageStore;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiMessage;
import com.qiheng.erp.ai.infrastructure.trace.AiAgentTraceRecorder;
import com.qiheng.erp.ai.capability.experience.ExperienceTaskService;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricDeadline;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricKnowledgeService;
import com.qiheng.erp.ai.agent.knowledge.budget.DomainKnowledgeAssembler;
import com.qiheng.erp.ai.agent.knowledge.budget.KnowledgeAdmissionOutcome;
import com.qiheng.erp.ai.agent.knowledge.budget.MetricKnowledgeAssembler;
import com.qiheng.erp.ai.agent.knowledge.budget.ProcessKnowledgeAssembler;
import com.qiheng.erp.ai.agent.knowledge.context.KnowledgeConversationHistory;
import com.qiheng.erp.ai.agent.knowledge.context.KnowledgeOmissionState;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricTurnResult;
import com.qiheng.erp.ai.agent.knowledge.context.DomainInjectionTrace;
import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessInjectionTrace;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainTurnResult;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessTurnResult;
import com.qiheng.erp.ai.shared.agent.AgentRunResumePort;
import com.qiheng.erp.ai.shared.agent.ConfirmationApplier;
import com.qiheng.erp.ai.shared.agent.ConfirmationExpiredException;
import com.qiheng.erp.ai.shared.agent.ConfirmationLease;
import com.qiheng.erp.ai.business.order.purchase.PurchaseConfirmationKeys;
import com.qiheng.erp.common.operation.BizOperationReceiptStore;
import com.qiheng.erp.common.operation.BusinessOperationTypes;
import com.qiheng.erp.ai.shared.constant.OrderToolNames;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.alibaba.cloud.ai.graph.streaming.StreamingOutput;
import com.qiheng.erp.ai.capability.sql.PermissionCodes;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.ai.agent.runtime.interceptor.ToolJsonInterceptor;
import com.qiheng.erp.common.exception.BizException;
import com.qiheng.erp.common.exception.ErrorCode;
import com.qiheng.erp.returnorder.domain.vo.ReturnOrderDetailVo;
import com.qiheng.erp.returnorder.service.IReturnOrderService;
import com.qiheng.erp.security.context.UserContext;
import com.qiheng.erp.security.service.LoginUserService;
import org.redisson.api.RLock;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import reactor.core.Disposable;
import reactor.core.publisher.Flux;
import reactor.core.publisher.FluxSink;
import reactor.core.scheduler.Schedulers;

import java.time.LocalDate;
import java.time.ZoneId;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import java.util.stream.Collectors;
import java.util.UUID;

import com.qiheng.erp.ai.agent.runtime.AgentRunKeys;
import com.qiheng.erp.ai.agent.main.AgentRunRecorder;
import com.qiheng.erp.ai.agent.runtime.interceptor.TrustedToolContextInterceptor;
/**
 * 主智能体的内部流式入口；身份在调用线程确认后传入运行配置。
 *
 * @author Li
 * @since 2026-10-27
 */
public final class MainAgentService implements AgentRunResumePort {
    private static final Logger log = LoggerFactory.getLogger(MainAgentService.class);
    private final ReactAgent agent;
    private final RedisSaver saver;
    private final AiConversationMapper conversations;
    private final LoginUserService users;
    private final ConversationExecutionLock locks;
    private final ConversationMessageStore messageStore;
    private final ObjectMapper mapper;
    private final AiAgentTraceMapper traceMapper;
    private final IReturnOrderService returnOrders;
    private final ExperienceTaskService experienceTasks;
    private final BizOperationReceiptStore operationReceipts;
    private final MetricKnowledgeService metricKnowledge;
    private final DomainKnowledgeService domainKnowledge;
    private final ProcessKnowledgeService processKnowledge;
    private final MetricKnowledgeAssembler metricAssembler = new MetricKnowledgeAssembler();
    private final DomainKnowledgeAssembler domainAssembler = new DomainKnowledgeAssembler();
    private final ProcessKnowledgeAssembler processAssembler = new ProcessKnowledgeAssembler();
    private final Map<String, RuntimeSnapshot> runs = new ConcurrentHashMap<>();
    private static final AtomicLong LOCK_OWNER = new AtomicLong(UUID.randomUUID().getMostSignificantBits());

    /** 人工确认节点前缀；命中表示图停在工具执行前。 */
    private static final String HITL_NODE_PREFIX = "_AGENT_HOOK_HITL";

    /** 用户未确认时写回模型的工具结果。 */
    private static final String CANCELLED_MODEL_RESULT =
            "用户未确认并开始了新的消息，本次操作已放弃，未生成或修改单据。";

    /** 工具调用中断后写回模型的结论。 */
    private static final String INTERRUPTED_MODEL_RESULT =
            "上次工具调用中断，未取得可确认的结果，请结合新消息判断下一步。";

    /** 识别中断结果用的文本标记。 */
    private static final String INTERRUPTED_MARKER = "上次工具调用中断";

    /** 用户未确认时写回页面的工具结果说明。 */
    private static final String CANCELLED_DISPLAY_MESSAGE = "用户未确认，已放弃本次操作。";
    /** 查询当前进程中的运行信息；进程重启后不作为历史记录使用。 */
    public record RuntimeSnapshot(String runId, String status, Map<String, Object> question) {}

    /**
     * 读取当前会话最近的运行标识；恢复运行时沿用它，避免历史被拆成两轮。
     *
     * @param userId 会话所属用户
     * @param conversationId 会话编号
     * @return 最近的运行标识；没有运行记录时返回 null
     */
    @Override
    public String currentRunIdForUser(long userId, long conversationId) {
        var snapshot = runs.get(userId + ":" + conversationId);
        if (snapshot != null) {
            return snapshot.runId();
        }
        // 进程重启后内存快照为空，回退到最近一轮的持久标识，避免历史被拆成两轮。
        return messageStore.latestRunId(userId, conversationId);
    }

    /** 查询当前进程的运行状态及有效追问，先校验会话归属。 */
    public RuntimeSnapshot currentForCurrentUser(long conversationId) {
        return currentForUser(UserContext.requireCurrentUser().getUserId(), conversationId);
    }

    /** 当前进程没有运行时，仅将数据库中的未结束状态视为中断。 */
    public String latestStatusForCurrentUser(long conversationId) {
        long userId = UserContext.requireCurrentUser().getUserId();
        if (conversations.selectOwned(conversationId, userId) == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND.getCode(), "会话不存在或无权访问");
        }
        String status = messageStore.latestRunStatus(userId, conversationId);
        if ("RUNNING".equals(status)) {
            return "RUNNING";
        }
        if ("FAILED".equals(status)) {
            return "FAILED";
        }
        // 等待用户确认不是中断，页面按待确认消息继续渲染。
        return "WAITING_USER".equals(status) ? "WAITING_USER" : "IDLE";
    }

    /**
     * 查询指定用户在指定会话的运行状态。
     *
     * @param userId 会话所属用户
     * @param conversationId 会话编号
     * @return 运行快照；本进程没有运行时返回 null
     */
    RuntimeSnapshot currentForUser(long userId, long conversationId) {
        if (conversations.selectOwned(conversationId, userId) == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND.getCode(), "会话不存在或无权访问");
        }
        return runs.get(userId + ":" + conversationId);
    }

    /**
     * 注入主智能体图、检查点与会话存储。
     *
     * @param agent 主智能体图
     * @param saver 检查点存储
     * @param conversations 会话数据访问
     * @param users 用户数据访问
     * @param locks 会话执行锁
     * @param messageStore 消息存储
     * @param mapper JSON 序列化组件
     * @param traceMapper 智能体流水写入通道
     */
    public MainAgentService(ReactAgent agent, RedisSaver saver, AiConversationMapper conversations, LoginUserService users,
                            ConversationExecutionLock locks, ConversationMessageStore messageStore,
                            ObjectMapper mapper, AiAgentTraceMapper traceMapper) {
        this(agent, saver, conversations, users, locks, messageStore, mapper, traceMapper, null);
    }

    /**
     * 注入主智能体图、检查点、会话存储与退货单读取能力。
     *
     * @param agent 主智能体图
     * @param saver 检查点存储
     * @param conversations 会话数据访问
     * @param users 用户数据访问
     * @param locks 会话执行锁
     * @param messageStore 消息存储
     * @param mapper JSON 序列化组件
     * @param traceMapper 智能体流水写入通道
     * @param returnOrders 退货单读取服务；用于在动作事件中补齐退货方向
     */
    public MainAgentService(ReactAgent agent, RedisSaver saver, AiConversationMapper conversations, LoginUserService users,
                            ConversationExecutionLock locks, ConversationMessageStore messageStore,
                            ObjectMapper mapper, AiAgentTraceMapper traceMapper, IReturnOrderService returnOrders) {
        this(agent, saver, conversations, users, locks, messageStore, mapper, traceMapper, returnOrders, null);
    }

    public MainAgentService(ReactAgent agent, RedisSaver saver, AiConversationMapper conversations, LoginUserService users,
                            ConversationExecutionLock locks, ConversationMessageStore messageStore,
                            ObjectMapper mapper, AiAgentTraceMapper traceMapper, IReturnOrderService returnOrders,
                            ExperienceTaskService experienceTasks) {
        this(agent, saver, conversations, users, locks, messageStore, mapper, traceMapper, returnOrders,
                experienceTasks, null);
    }

    /**
     * 注入通用业务回执查询，用于新消息作废前拦截已经创建采购单的确认。
     *
     * @param operationReceipts 通用业务操作回执存储；测试可为空
     */
    public MainAgentService(ReactAgent agent, RedisSaver saver, AiConversationMapper conversations, LoginUserService users,
                            ConversationExecutionLock locks, ConversationMessageStore messageStore,
                            ObjectMapper mapper, AiAgentTraceMapper traceMapper, IReturnOrderService returnOrders,
                            ExperienceTaskService experienceTasks, BizOperationReceiptStore operationReceipts) {
        this(agent, saver, conversations, users, locks, messageStore, mapper, traceMapper, returnOrders,
                experienceTasks, operationReceipts, null);
    }

    /** 注入可选指标知识服务；为空时保持原有主智能体调用路径。 */
    public MainAgentService(ReactAgent agent, RedisSaver saver, AiConversationMapper conversations, LoginUserService users,
                            ConversationExecutionLock locks, ConversationMessageStore messageStore,
                            ObjectMapper mapper, AiAgentTraceMapper traceMapper, IReturnOrderService returnOrders,
                            ExperienceTaskService experienceTasks, BizOperationReceiptStore operationReceipts,
                            MetricKnowledgeService metricKnowledge) {
        this(agent, saver, conversations, users, locks, messageStore, mapper, traceMapper, returnOrders,
                experienceTasks, operationReceipts, metricKnowledge, null);
    }

    /** 注入领域知识服务；与指标层相互独立，任一失败不阻塞另一层。 */
    public MainAgentService(ReactAgent agent, RedisSaver saver, AiConversationMapper conversations, LoginUserService users,
                            ConversationExecutionLock locks, ConversationMessageStore messageStore,
                            ObjectMapper mapper, AiAgentTraceMapper traceMapper, IReturnOrderService returnOrders,
                            ExperienceTaskService experienceTasks, BizOperationReceiptStore operationReceipts,
                            MetricKnowledgeService metricKnowledge, DomainKnowledgeService domainKnowledge) {
        this(agent, saver, conversations, users, locks, messageStore, mapper, traceMapper, returnOrders,
                experienceTasks, operationReceipts, metricKnowledge, domainKnowledge, null);
    }

    /** 注入操作流程知识服务；仅主智能体准备/注入/复核流程知识，分析/SQL/报告不接入。 */
    public MainAgentService(ReactAgent agent, RedisSaver saver, AiConversationMapper conversations, LoginUserService users,
                            ConversationExecutionLock locks, ConversationMessageStore messageStore,
                            ObjectMapper mapper, AiAgentTraceMapper traceMapper, IReturnOrderService returnOrders,
                            ExperienceTaskService experienceTasks, BizOperationReceiptStore operationReceipts,
                            MetricKnowledgeService metricKnowledge, DomainKnowledgeService domainKnowledge,
                            ProcessKnowledgeService processKnowledge) {
        this.agent = agent;
        this.saver = saver;
        this.conversations = conversations;
        this.users = users;
        this.locks = locks;
        this.messageStore = messageStore;
        this.mapper = mapper;
        this.traceMapper = traceMapper;
        this.returnOrders = returnOrders;
        this.experienceTasks = experienceTasks;
        this.operationReceipts = operationReceipts;
        this.metricKnowledge = metricKnowledge;
        this.domainKnowledge = domainKnowledge;
        this.processKnowledge = processKnowledge;
    }

    /**
     * 从登录上下文捕获身份，避免流执行换线程后丢失用户。
     *
     * @param conversationId 会话编号
     * @param input 用户输入
     * @return 内部图事件流
     * @throws GraphRunnerException 图运行失败
     */
    public Flux<NodeOutput> streamForCurrentUser(long conversationId, String input) throws GraphRunnerException {
        return streamForCurrentUser(conversationId, input, UUID.randomUUID().toString());
    }

    /**
     * 由运行通道预分配轮次标识，确保快照与数据库消息使用同一标识。
     *
     * @param conversationId 会话编号
     * @param input 用户输入
     * @param runId 本轮运行标识
     * @return 内部图事件流
     * @throws GraphRunnerException 图运行失败
     */
    public Flux<NodeOutput> streamForCurrentUser(long conversationId, String input, String runId) throws GraphRunnerException {
        long userId = UserContext.requireCurrentUser().getUserId();
        if (conversations.selectOwned(conversationId, userId) == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND.getCode(), "会话不存在或无权访问");
        }
        var user = users.findByUserId(userId);
        var permissions = PermissionCodes.of(user);
        if (user == null || (!permissions.contains("*") && !permissions.contains("ai:assistant:use"))) {
            throw new IllegalStateException("当前用户无 AI 使用权限");
        }
        if (input == null || input.isBlank()) {
            throw new IllegalArgumentException("消息不能为空");
        }
        return execute(userId, conversationId, input, runId);
    }

    /** 仅供可信服务端使用，校验会话归属并隔离用户与会话检查点。 */
    Flux<NodeOutput> streamForUser(long userId, long conversationId, String input) throws GraphRunnerException {
        if (input == null || input.isBlank()) {
            throw new IllegalArgumentException("消息不能为空");
        }
        return execute(userId, conversationId, input, UUID.randomUUID().toString());
    }

    /**
     * 在会话锁内验证身份，并启动新消息或恢复追问。
     *
     * @param userId 会话所属用户
     * @param conversationId 会话编号
     * @param input 用户输入
     * @param requestedRunId 本轮运行标识
     * @return 内部图事件流
     */
    private Flux<NodeOutput> execute(long userId, long conversationId, String input, String requestedRunId) {
        String businessDate = LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();
        var config = baseConfig(userId, conversationId, businessDate);
        return Flux.defer(() -> {
            RLock lock = locks.of(conversationId);
            long owner = LOCK_OWNER.incrementAndGet();
            return Flux.create(sink -> lock.tryLockAsync(owner).whenCompleteAsync((acquired, failure) -> {
                if (failure != null) {
                    sink.error(failure);
                    return;
                }
                if (!acquired) {
                    sink.error(new IllegalStateException("会话正在执行其他任务"));
                    return;
                }
                if (sink.isCancelled()) {
                    lock.unlockAsync(owner).whenComplete((ignored, error) -> {
                        if (error != null) {
                            log.error("主智能体取消订阅后释放会话锁失败 conversationId={}", conversationId, error);
                        }
                    });
                    return;
                }
                try {
                    // 锁内检查，避免会话删除或权限撤销与启动并发。
                    checkAccess(userId, conversationId);
                    var checkpoint = saver.get(config);
                    // 用户没确认就发了新消息：作废待确认草稿，避免两个状态并存。
                    if (checkpoint.isPresent() && checkpoint.get().getNextNodeId() != null
                            && checkpoint.get().getNextNodeId().startsWith(HITL_NODE_PREFIX)) {
                        cancelPendingConfirmation(checkpoint.get(), config, userId, conversationId);
                    }
                    if (checkpoint.isPresent() && "_AGENT_TOOL_".equals(checkpoint.get().getNextNodeId())) {
                        var current = checkpoint.get();
                        if (hasPendingToolCalls(current)) {
                            var messages = (List<?>) current.getState().get("messages");
                            var assistant = (AssistantMessage) messages.getLast();
                            var responses = assistant.getToolCalls().stream().map(call ->
                                    new ToolResponseMessage.ToolResponse(call.id(), call.name(),
                                            INTERRUPTED_MODEL_RESULT))
                                    .toList();
                            var result = ToolResponseMessage.builder().responses(responses).build();
                            // 先写入原调用的中断结果，避免新消息之前缺少工具响应。
                            agent.getAndCompileGraph().updateState(
                                    RunnableConfig.builder(config).checkPointId(current.getId()).build(),
                                    Map.of("messages", List.of(result)));
                        } else if (!hasInterruptedToolResult(current)) {
                            throw new IllegalStateException("会话存在未完成的其他工具调用，请先确认执行状态");
                        }
                    }
                    var traces = new AiAgentTraceRecorder(traceMapper, mapper,
                            new AiAgentTraceRecorder.Scope(userId, conversationId, requestedRunId, "MAIN"));
                    var recorder = new AgentRunRecorder(messageStore, mapper, traces, userId, conversationId,
                            requestedRunId);
                    recorder.start(input);
                    String runKey = userId + ":" + conversationId;
                    String runId = recorder.runId();
                    MetricTurnResult metricTurn = prepareMetricTurn(userId, conversationId, input,
                            checkpoint.orElse(null));
                    if (metricTurn != null && metricTurn.trace() != null) {
                        traces.record("METRIC_RETRIEVAL", metricTurn.trace());
                    }
                    DomainTurnResult domainTurn = prepareDomainTurn(userId, conversationId, input,
                            checkpoint.orElse(null));
                    if (domainTurn != null && domainTurn.trace() != null) {
                        traces.record("DOMAIN_RETRIEVAL", domainTurn.trace());
                    }
                    ProcessTurnResult processTurn = prepareProcessTurn(userId, conversationId, input,
                            checkpoint.orElse(null));
                    if (processTurn != null && processTurn.trace() != null) {
                        traces.record("PROCESS_RETRIEVAL", processTurn.trace());
                    }
                    KnowledgeOmissionState omission = omissionStateOf(checkpoint.orElse(null));
                    KnowledgeAdmissionOutcome<MetricKnowledgeRuntime> metricOutcome =
                            metricAssembler.assemble(metricTurn, omission);
                    omission = metricOutcome.omissionState();
                    KnowledgeAdmissionOutcome<DomainKnowledgeRuntime> domainOutcome =
                            domainAssembler.assemble(domainTurn, omission);
                    omission = domainOutcome.omissionState();
                    KnowledgeAdmissionOutcome<ProcessKnowledgeRuntime> processOutcome =
                            processAssembler.assemble(processTurn, omission);
                    omission = processOutcome.omissionState();
                    restoreGuardTemp(processOutcome.runtime(), checkpoint.orElse(null));
                    runs.put(runKey, new RuntimeSnapshot(runId, "RUNNING", null));
                    sink.next(NodeOutput.of("run_started", "main_agent", new OverAllState(
                            Map.of("runId", runId, "conversationId", String.valueOf(conversationId))), null));
                    subscribeRun(config, recorder, runKey, runId, input, lock, owner, sink, false,
                            metricOutcome.runtime(), domainOutcome.runtime(), processOutcome.runtime(), omission);
                } catch (Exception error) {
                    log.error("主智能体启动失败 conversationId={}", conversationId, error);
                    finish(lock, owner, sink, error);
                }
            }));
        });
    }

    /**
     * 在会话锁内写入确认结果并恢复运行；检查、写结果、启动恢复共用同一把锁。
     *
     * @param userId 会话所属用户
     * @param conversationId 会话编号
     * @param runId 恢复运行标识，沿用原轮次
     * @param applier 锁内执行的确认写入
     * @return 内部图事件流
     */
    @Override
    public Flux<NodeOutput> resumeAfterConfirmation(long userId, long conversationId, String runId,
                                                    ConfirmationApplier applier) {
        String businessDate = LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();
        var config = baseConfig(userId, conversationId, businessDate);
        return Flux.defer(() -> {
            RLock lock = locks.of(conversationId);
            long owner = LOCK_OWNER.incrementAndGet();
            return Flux.create(sink -> lock.tryLockAsync(owner).whenCompleteAsync((acquired, failure) -> {
                if (failure != null) {
                    sink.error(failure);
                    return;
                }
                if (!acquired) {
                    sink.error(new IllegalStateException("会话正在执行其他任务"));
                    return;
                }
                if (sink.isCancelled()) {
                    lock.unlockAsync(owner).whenComplete((ignored, error) -> {
                        if (error != null) {
                            log.error("主智能体取消订阅后释放会话锁失败 conversationId={}", conversationId, error);
                        }
                    });
                    return;
                }
                try {
                    checkAccess(userId, conversationId);
                    // 锁内重新读取检查点，避免快检之后状态已被其他请求改变。
                    var checkpoint = saver.get(config).orElseThrow(ConfirmationExpiredException::new);
                    applier.apply(config, checkpoint);
                    // applier 可能写入业务回执、门禁补充规则及清理后的临时凭证；必须重新读取最新检查点再构建运行态，
                    // 避免旧快照在 BEFORE_AGENT 阶段覆盖刚写入的 State。
                    Checkpoint latest = saver.get(config).orElse(checkpoint);
                    var traces = new AiAgentTraceRecorder(traceMapper, mapper,
                            new AiAgentTraceRecorder.Scope(userId, conversationId, runId, "MAIN"));
                    var recorder = new AgentRunRecorder(messageStore, mapper, traces, userId, conversationId, runId);
                    String runKey = userId + ":" + conversationId;
                    runs.put(runKey, new RuntimeSnapshot(runId, "RUNNING", null));
                    sink.next(NodeOutput.of("run_started", "main_agent", new OverAllState(
                            Map.of("runId", runId, "conversationId", String.valueOf(conversationId))), null));
                    // 工具结果已经写入检查点，直接沿用原配置恢复，避免 withResume 注入的占位反馈被人工钩子拒绝。
                    MetricTurnResult metricTurn = revalidateMetricTurn(userId, latest);
                    DomainTurnResult domainTurn = revalidateDomainTurn(userId, latest);
                    ProcessTurnResult processTurn = revalidateProcessTurn(userId, latest);
                    KnowledgeOmissionState omission = omissionStateOf(latest);
                    KnowledgeAdmissionOutcome<MetricKnowledgeRuntime> metricOutcome =
                            metricAssembler.revalidate(metricTurn, omission);
                    omission = metricOutcome.omissionState();
                    KnowledgeAdmissionOutcome<DomainKnowledgeRuntime> domainOutcome =
                            domainAssembler.revalidate(domainTurn, omission);
                    omission = domainOutcome.omissionState();
                    KnowledgeAdmissionOutcome<ProcessKnowledgeRuntime> processOutcome =
                            processAssembler.revalidate(processTurn, omission);
                    omission = processOutcome.omissionState();
                    ProcessKnowledgeRuntime processRuntime = processOutcome.runtime();
                    restoreGuardTemp(processRuntime, latest);
                    subscribeRun(config, recorder, runKey, runId, Map.of(), lock, owner, sink, false,
                            metricOutcome.runtime(), domainOutcome.runtime(), processRuntime, omission);
                } catch (Exception error) {
                    log.error("主智能体启动失败 conversationId={}", conversationId, error);
                    finish(lock, owner, sink, error);
                }
            }));
        });
    }

    /**
     * 同步获取会话锁并在 HTTP 线程持有，供确认接口在返回响应前完成业务和 Checkpoint 写入。
     *
     * <p>显式 owner 保证 HTTP 线程与后台运行线程能够交接锁；业务调用保留 HTTP 线程的
     * 登录上下文。拿不到锁时立即失败，调用方按“处理中”返回给前端退避重试。</p>
     */
    @Override
    public ConfirmationLease acquireConfirmationLease(long userId, long conversationId, String runId) {
        String businessDate = LocalDate.now(ZoneId.of("Asia/Shanghai")).toString();
        var config = baseConfig(userId, conversationId, businessDate);
        RLock lock = locks.of(conversationId);
        long owner = LOCK_OWNER.incrementAndGet();
        boolean acquired;
        var future = lock.tryLockAsync(owner).toCompletableFuture();
        try {
            acquired = future.get(2, TimeUnit.SECONDS);
        } catch (Exception error) {
            if (error instanceof InterruptedException) {
                Thread.currentThread().interrupt();
            }
            // 等待超时后若异步加锁稍后成功，必须立即释放，避免锁泄漏。
            future.whenComplete((ok, ignored) -> {
                if (Boolean.TRUE.equals(ok)) {
                    lock.unlockAsync(owner);
                }
            });
            throw new IllegalStateException("会话正在执行其他任务", error);
        }
        if (!acquired) {
            throw new IllegalStateException("会话正在执行其他任务");
        }
        try {
            checkAccess(userId, conversationId);
            Checkpoint checkpoint = saver.get(config)
                    .orElseThrow(ConfirmationExpiredException::new);
            return new HeldConfirmationLease(userId, conversationId, runId, config, checkpoint, lock, owner);
        } catch (RuntimeException error) {
            lock.unlockAsync(owner);
            throw error;
        }
    }

    /** 已经持有会话锁的确认租约：把确认写入和后续模型运行放在同一把锁里。 */
    private final class HeldConfirmationLease implements ConfirmationLease {
        private final long userId;
        private final long conversationId;
        private final String runId;
        private final RunnableConfig config;
        private final Checkpoint checkpoint;
        private final RLock lock;
        private final long owner;
        private final AtomicBoolean released = new AtomicBoolean();

        private HeldConfirmationLease(long userId, long conversationId, String runId, RunnableConfig config,
                                      Checkpoint checkpoint, RLock lock, long owner) {
            this.userId = userId;
            this.conversationId = conversationId;
            this.runId = runId;
            this.config = config;
            this.checkpoint = checkpoint;
            this.lock = lock;
            this.owner = owner;
        }

        @Override
        public RunnableConfig config() {
            return config;
        }

        @Override
        public Checkpoint checkpoint() {
            return checkpoint;
        }

        private final AtomicBoolean started = new AtomicBoolean();

        @Override
        public Flux<NodeOutput> startRun() {
            return Flux.defer(() -> Flux.create(sink -> {
                if (!started.compareAndSet(false, true)) {
                    // 重复订阅只拒绝本次订阅，不能释放第一次运行正在持有的同一把会话锁。
                    sink.error(new IllegalStateException("确认已启动模型运行，不能重复订阅"));
                    return;
                }
                try {
                    // 锁已由确认阶段持有，这里只启动模型运行，不再二次加锁。
                    checkAccess(userId, conversationId);
                    var traces = new AiAgentTraceRecorder(traceMapper, mapper,
                            new AiAgentTraceRecorder.Scope(userId, conversationId, runId, "MAIN"));
                    var recorder = new AgentRunRecorder(messageStore, mapper, traces, userId, conversationId, runId);
                    String runKey = userId + ":" + conversationId;
                    Checkpoint latest = saver.get(config).orElse(checkpoint);
                    MetricTurnResult metricTurn = revalidateMetricTurn(userId, latest);
                    DomainTurnResult domainTurn = revalidateDomainTurn(userId, latest);
                    ProcessTurnResult processTurn = revalidateProcessTurn(userId, latest);
                    KnowledgeOmissionState omission = omissionStateOf(latest);
                    KnowledgeAdmissionOutcome<MetricKnowledgeRuntime> metricOutcome =
                            metricAssembler.revalidate(metricTurn, omission);
                    omission = metricOutcome.omissionState();
                    KnowledgeAdmissionOutcome<DomainKnowledgeRuntime> domainOutcome =
                            domainAssembler.revalidate(domainTurn, omission);
                    omission = domainOutcome.omissionState();
                    KnowledgeAdmissionOutcome<ProcessKnowledgeRuntime> processOutcome =
                            processAssembler.revalidate(processTurn, omission);
                    omission = processOutcome.omissionState();
                    ProcessKnowledgeRuntime processRuntime = processOutcome.runtime();
                    restoreGuardTemp(processRuntime, latest);
                    runs.put(runKey, new RuntimeSnapshot(runId, "RUNNING", null));
                    sink.next(NodeOutput.of("run_started", "main_agent", new OverAllState(
                            Map.of("runId", runId, "conversationId", String.valueOf(conversationId))), null));
                    subscribeRun(config, recorder, runKey, runId, Map.of(), lock, owner, sink, true,
                            metricOutcome.runtime(), domainOutcome.runtime(), processRuntime, omission);
                } catch (Exception error) {
                    log.error("主智能体启动失败 conversationId={}", conversationId, error);
                    finish(lock, owner, sink, error);
                }
            }));
        }

        @Override
        public void release() {
            if (!released.compareAndSet(false, true)) {
                return;
            }
            lock.unlockAsync(owner).whenComplete((ignored, error) -> {
                if (error != null) {
                    log.error("确认失败后释放会话锁失败 conversationId={}", conversationId, error);
                }
            });
        }
    }

    /** 组装本轮运行配置，补上可信身份与业务日期。 */
    private RunnableConfig baseConfig(long userId, long conversationId, String businessDate) {
        return RunnableConfig.builder().threadId("main:" + userId + ":" + conversationId)
                .addMetadata("businessDate", businessDate)
                .addMetadata(AgentToolContext.TRUSTED_CONTEXT,
                        new AgentToolContext(userId, conversationId, businessDate))
                .build();
    }

    /** 校验会话归属与 AI 使用权限，启动和恢复共用。 */
    private void checkAccess(long userId, long conversationId) {
        if (conversations.selectOwned(conversationId, userId) == null) {
            throw new BizException(ErrorCode.DATA_NOT_FOUND.getCode(), "会话不存在或无权访问");
        }
        var user = users.findByUserId(userId);
        var permissions = PermissionCodes.of(user);
        if (user == null || (!permissions.contains("*") && !permissions.contains("ai:assistant:use"))) {
            throw new IllegalStateException("当前用户无 AI 使用权限");
        }
    }

    /** 新需求进入 Planner 前执行一次指标识别与回表；异常时降级为无新指标，不阻塞业务。 */
    private MetricTurnResult prepareMetricTurn(long userId, long conversationId, String input, Checkpoint checkpoint) {
        if (metricKnowledge == null) {
            return null;
        }
        try {
            // 5 秒预算从 MainAgentService 拿到服务后立即建立，覆盖权限读取、检查点解析与整轮指标准备。
            MetricDeadline deadline = metricKnowledge.startDeadline();
            var permissions = metricPermissions(users, userId, deadline);
            Map<String, Object> state = checkpoint == null || checkpoint.getState() == null
                    ? Map.of() : checkpoint.getState();
            Object existing = state.get(MetricKnowledgeRuntime.STATE_KEY);
            return metricKnowledge.prepareTurn(userId, conversationId, permissions, input,
                    KnowledgeConversationHistory.completedTurns(messagesOf(state), input), existing, deadline);
        } catch (RuntimeException error) {
            log.warn("指标知识准备异常，降级为不注入指标 conversationId={} errorType={}",
                    conversationId, error.getClass().getSimpleName());
            return unavailableMetricTurn();
        }
    }

    /** 恢复运行或人工确认后只复核已有指标状态、权限和版本，不重复检索。 */
    private MetricTurnResult revalidateMetricTurn(long userId, Checkpoint checkpoint) {
        if (metricKnowledge == null) {
            return null;
        }
        try {
            MetricDeadline deadline = metricKnowledge.startDeadline();
            var permissions = metricPermissions(users, userId, deadline);
            Map<String, Object> state = checkpoint == null || checkpoint.getState() == null
                    ? Map.of() : checkpoint.getState();
            Object existing = state.get(MetricKnowledgeRuntime.STATE_KEY);
            return metricKnowledge.revalidateOnly(permissions, existing, deadline);
        } catch (RuntimeException error) {
            log.warn("指标知识恢复复核异常，暂停使用已有指标 errorType={}", error.getClass().getSimpleName());
            return unavailableMetricTurn();
        }
    }

    private MetricTurnResult unavailableMetricTurn() {
        // 复核/准备异常时本轮不使用未核验指标，但禁止替换已有检查点。
        return new MetricTurnResult(Map.of(), Map.of(), java.util.Set.of(), java.util.Set.of(),
                List.of("暂时无法核实会话中的指标定义，本轮未使用历史指标。"), false,
                com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot.empty(), 512, 0, false, null, null);
    }

    /** 新用户轮准备领域知识；异常时降级为不可用且不覆盖旧 checkpoint。 */
    private DomainTurnResult prepareDomainTurn(long userId, long conversationId, String input, Checkpoint checkpoint) {
        if (domainKnowledge == null) {
            return null;
        }
        try {
            Map<String, Object> state = checkpoint == null || checkpoint.getState() == null
                    ? Map.of() : checkpoint.getState();
            Object existing = state.get(DomainKnowledgeRuntime.STATE_KEY);
            return domainKnowledge.prepareTurn(input,
                    KnowledgeConversationHistory.completedTurns(messagesOf(state), input), existing,
                    "user_turn", false);
        } catch (RuntimeException error) {
            log.warn("领域知识准备异常，降级为不注入未核实领域知识 conversationId={} errorType={}",
                    conversationId, error.getClass().getSimpleName());
            return unavailableDomainTurn();
        }
    }

    /** 恢复/审批继续时只复核领域知识状态和版本，不重新判断或检索。 */
    private DomainTurnResult revalidateDomainTurn(long userId, Checkpoint checkpoint) {
        if (domainKnowledge == null) {
            return null;
        }
        try {
            Map<String, Object> state = checkpoint == null || checkpoint.getState() == null
                    ? Map.of() : checkpoint.getState();
            Object existing = state.get(DomainKnowledgeRuntime.STATE_KEY);
            return domainKnowledge.revalidateOnly(existing);
        } catch (RuntimeException error) {
            log.warn("领域知识恢复复核异常，暂停使用已有领域知识 errorType={}",
                    error.getClass().getSimpleName());
            return unavailableDomainTurn();
        }
    }

    private DomainTurnResult unavailableDomainTurn() {
        return new DomainTurnResult(Map.of(), Map.of(), java.util.Set.of(), java.util.Set.of(),
                java.util.Set.of(), Map.of(), List.of(), Map.of(),
                List.of("暂时无法核实会话中的领域知识，本轮未使用历史知识。"), false, 512, 0, null);
    }

    /** 新用户轮准备操作流程知识；异常时降级为不注入且不覆盖旧 checkpoint。 */
    private ProcessTurnResult prepareProcessTurn(long userId, long conversationId, String input,
                                                 Checkpoint checkpoint) {
        if (processKnowledge == null) {
            return null;
        }
        try {
            // 整体预算在进入流程准备前建立，覆盖排队、模型、检索、回查与会话状态复核。
            var deadline = processKnowledge.startDeadline();
            Map<String, Object> state = checkpoint == null || checkpoint.getState() == null
                    ? Map.of() : checkpoint.getState();
            Object existing = state.get(ProcessKnowledgeRuntime.STATE_KEY);
            return processKnowledge.prepareTurn(input,
                    KnowledgeConversationHistory.completedTurns(messagesOf(state), input), existing,
                    "user_turn", false, deadline);
        } catch (RuntimeException error) {
            log.warn("操作流程知识准备异常，降级为不注入流程知识 conversationId={} errorType={}",
                    conversationId, error.getClass().getSimpleName());
            return unavailableProcessTurn();
        }
    }

    /** 恢复运行/人工确认继续时只复核操作流程知识状态与版本，不重新判断或检索。 */
    private ProcessTurnResult revalidateProcessTurn(long userId, Checkpoint checkpoint) {
        if (processKnowledge == null) {
            return null;
        }
        try {
            var deadline = processKnowledge.startDeadline();
            Map<String, Object> state = checkpoint == null || checkpoint.getState() == null
                    ? Map.of() : checkpoint.getState();
            Object existing = state.get(ProcessKnowledgeRuntime.STATE_KEY);
            return processKnowledge.revalidateOnly(existing, deadline);
        } catch (RuntimeException error) {
            log.warn("操作流程知识恢复复核异常，暂停使用已有流程知识 errorType={}",
                    error.getClass().getSimpleName());
            return unavailableProcessTurn();
        }
    }

    /** 恢复预算已满时门禁记录的本次任务临时规则凭证。 */
    private void restoreGuardTemp(ProcessKnowledgeRuntime runtime, Checkpoint checkpoint) {
        if (runtime == null || checkpoint == null || checkpoint.getState() == null) {
            return;
        }
        runtime.restoreGuardTemp(checkpoint.getState().get(ProcessKnowledgeRuntime.GUARD_TEMP_STATE_KEY));
    }

    private ProcessTurnResult unavailableProcessTurn() {
        return new ProcessTurnResult(Map.of(), Map.of(), java.util.Set.of(), java.util.Set.of(),
                List.of("暂时无法核实会话中的操作流程知识，本轮未使用历史知识。"), false, 10000, 2000, null);
    }

    private KnowledgeOmissionState omissionStateOf(Checkpoint checkpoint) {
        Map<String, Object> state = checkpoint == null || checkpoint.getState() == null
                ? Map.of() : checkpoint.getState();
        return KnowledgeOmissionState.read(state.get(KnowledgeOmissionState.STATE_KEY));
    }

    /** 在同一截止时间内读取指标权限，超时后不得把迟到结果交给本轮。 */
    static List<String> metricPermissions(LoginUserService users, long userId, MetricDeadline deadline) {
        var executor = Executors.newVirtualThreadPerTaskExecutor();
        var task = executor.submit(() -> PermissionCodes.of(users.findByUserId(userId)));
        try {
            return task.get(deadline.remainingNanos(), TimeUnit.NANOSECONDS);
        } catch (TimeoutException | ExecutionException error) {
            task.cancel(true);
            throw new IllegalStateException("读取指标权限失败或超时", error);
        } catch (InterruptedException error) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("读取指标权限被中断", error);
        } finally {
            executor.shutdownNow();
        }
    }

    private List<Message> messagesOf(Map<String, Object> state) {
        Object raw = state.get("messages");
        if (!(raw instanceof List<?> list)) {
            return List.of();
        }
        List<Message> messages = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof Message message) {
                messages.add(message);
            }
        }
        return messages;
    }

    /** 只在首次订阅前重建一次，不能对已启动的流 retry，否则可能重放业务工具。 */
    private Flux<NodeOutput> openResumeStream(Map<String, Object> input, RunnableConfig config,
                                              boolean retryStart, FluxSink<NodeOutput> sink) throws Exception {
        try {
            return agent.stream(input, config);
        } catch (Exception failure) {
            if (!retryStart || sink.isCancelled() || Thread.currentThread().isInterrupted()
                    || failure instanceof InterruptedException) {
                throw failure;
            }
            log.warn("确认已写入，重新构建模型运行流 threadId={}", config.threadId(), failure);
            return agent.stream(input, config);
        }
    }

    /**
     * 订阅内部运行流，持久化完整消息并维护本轮状态。
     *
     * @param config 本轮运行配置
     * @param recorder 本轮消息记录器
     * @param runKey 运行状态键
     * @param runId 本轮运行标识
     * @param input 用户输入
     * @param lock 会话执行锁
     * @param owner 本次锁持有者标识
     * @param sink 外部事件出口
     * @param retryStart 仅已落确认结果并持有租约的恢复请求可重试构建运行流
     * @throws Exception 订阅建立失败
     */
    private void subscribeRun(RunnableConfig config, AgentRunRecorder recorder, String runKey, String runId,
                              Object input, RLock lock, long owner, FluxSink<NodeOutput> sink,
                              boolean retryStart, MetricKnowledgeRuntime metricRuntime,
                              DomainKnowledgeRuntime domainRuntime, ProcessKnowledgeRuntime processRuntime,
                              KnowledgeOmissionState omissionState)
            throws Exception {
        var events = new RuntimeEventForwarder(sink::next, runId);
        var runConfigBuilder = RunnableConfig.builder(config)
                .addMetadata("runId", runId)
                .addMetadata(ToolJsonInterceptor.ERROR_COUNT, new AtomicInteger())
                .addMetadata("messageRecorder", recorder)
                .addMetadata(AgentRunKeys.TOOL_EVENTS, (Consumer<NodeOutput>) event -> {
                    if ("tool_finished".equals(event.node())) {
                        var data = event.state().data();
                        recorder.toolFinished((String) data.get("toolCallId"), (String) data.get("label"),
                                (String) data.get("status"), ((Number) data.get("durationMs")).longValue());
                    } else if ("analysis_summary".equals(event.node())) {
                        // 分析过程只在总结事件里携带完整步骤，一次写入即可保证回看内容完整。
                        recorder.analysis(event.state().data());
                    } else if ("report_progress".equals(event.node()) || "report_ready".equals(event.node())) {
                        recorder.report(event.node(), event.state().data());
                    }
                    events.toolEvent(event);
                })
                .addMetadata(AgentRunKeys.RECORD_TOOL_CALL, (Consumer<ToolCallRequest>) request -> {
                    // 等待用户处理的工具需要把调用编号带到用户操作事件上。
                    if (waitingUserTool(request.getToolName())) {
                        events.questionCall(request.getToolCallId());
                    }
                    var checkpoint = saver.get(config);
                    var messages = checkpoint.map(value -> value.getState().get("messages")).orElse(null);
                    AssistantMessage assistant = messages instanceof List<?> list && !list.isEmpty()
                            && list.getLast() instanceof AssistantMessage message ? message : null;
                    if (assistant != null && assistant.getToolCalls().stream()
                            .noneMatch(call -> request.getToolCallId().equals(call.id()))) {
                        assistant = null;
                    }
                    recorder.toolCall(request.getToolCallId(), request.getToolName(), request.getArguments(), assistant);
                });
        if (metricRuntime != null) {
            runConfigBuilder.addMetadata(MetricKnowledgeRuntime.METADATA_KEY, metricRuntime);
        }
        if (domainRuntime != null) {
            runConfigBuilder.addMetadata(DomainKnowledgeRuntime.METADATA_KEY, domainRuntime);
        }
        if (processRuntime != null) {
            runConfigBuilder.addMetadata(ProcessKnowledgeRuntime.METADATA_KEY, processRuntime);
        }
        runConfigBuilder.addMetadata(KnowledgeOmissionState.METADATA_KEY,
                omissionState == null ? KnowledgeOmissionState.empty() : omissionState);
        var runConfig = runConfigBuilder.build();
        // 新消息交由模型结合已配对的工具历史处理。
        Flux<NodeOutput> stream;
        try {
            stream = input instanceof Map<?, ?> map
                    ? openResumeStream((Map<String, Object>) map, runConfig, retryStart, sink)
                    : agent.stream(String.valueOf(input), runConfig);
        } catch (Exception error) {
            recorder.status("FAILED", "AGENT_EXECUTION_FAILED");
            runs.put(runKey, new RuntimeSnapshot(runId, "FAILED", null));
            throw error;
        }
        var reachedEnd = new AtomicBoolean();
        stream.doOnNext(output -> {
                    // 节点完成后提取完整消息，流式片段只用于实时展示。
                    if (output.isEND() || output instanceof StreamingOutput<?> streaming
                            && streaming.message() instanceof ToolResponseMessage) {
                        if (output.isEND()) {
                            recorder.capture(output);
                            reachedEnd.set(true);
                        }
                        if (output instanceof StreamingOutput<?> streaming
                                && streaming.message() instanceof ToolResponseMessage response
                                && response.getResponses().stream().anyMatch(item -> waitingUserTool(item.name()))) {
                            runs.put(runKey, new RuntimeSnapshot(runId, "RUNNING", null));
                        }
                    }
                }).subscribeOn(Schedulers.boundedElastic())
                .subscribe(events::graphEvent, error -> {
                    log.error("主智能体运行失败 runId={}", runId, error);
                    try {
                        events.flush();
                        recorder.status("FAILED", "AGENT_EXECUTION_FAILED");
                    } catch (Exception statusError) {
                        log.error("主智能体失败状态写入失败 runId={}", runId, statusError);
                    } finally {
                        runs.put(runKey, new RuntimeSnapshot(runId, "FAILED", null));
                        finish(lock, owner, sink, error);
                    }
                }, () -> {
                    try {
                        events.flush();
                        if (domainRuntime != null) {
                            try {
                                recorder.recordTrace("DOMAIN_INJECTION",
                                        DomainInjectionTrace.from(runId, domainRuntime));
                            } catch (RuntimeException traceError) {
                                log.warn("领域知识渲染轨迹记录失败 runId={} errorType={}", runId,
                                        traceError.getClass().getSimpleName());
                            }
                        }
                        if (processRuntime != null) {
                            try {
                                recorder.recordTrace("PROCESS_INJECTION",
                                        ProcessInjectionTrace.from(runId, processRuntime));
                            } catch (RuntimeException traceError) {
                                log.warn("流程知识渲染轨迹记录失败 runId={} errorType={}", runId,
                                        traceError.getClass().getSimpleName());
                            }
                        }
                        // 图停在人工确认节点时不会发出结束节点，先判断再校验是否完整。
                        var pendingConfirmation = saver.get(runConfig)
                                .filter(checkpoint -> checkpoint.getNextNodeId() != null
                                        && checkpoint.getNextNodeId().startsWith(HITL_NODE_PREFIX));
                        if (pendingConfirmation.isPresent()) {
                            publishPendingConfirmation(pendingConfirmation.get(), runId, runKey, recorder, sink);
                            recorder.status("WAITING_USER", null);
                            runs.put(runKey, new RuntimeSnapshot(runId, "WAITING_USER", null));
                            finish(lock, owner, sink, null);
                            return;
                        }
                        if (!reachedEnd.get()) {
                            recorder.status("FAILED", "AGENT_STREAM_INCOMPLETE");
                            runs.put(runKey, new RuntimeSnapshot(runId, "FAILED", null));
                            finish(lock, owner, sink, new IllegalStateException("主智能体运行流未到达结束节点"));
                            return;
                        }
                        // 模型调用失败时图仍然跑到结束节点，但本轮必须记为失败，不能算完成。
                        if (recorder.modelFailed()) {
                            recorder.status("FAILED", "MODEL_CALL_FAILED");
                            registerExperienceTask(recorder, "TASK_FAILED");
                            runs.put(runKey, new RuntimeSnapshot(runId, "FAILED", null));
                            finish(lock, owner, sink, null);
                            return;
                        }
                        // 追问参数连续非法时业务上算失败，但最终说明已经保存。
                        if (recorder.clarificationValidationFailed()) {
                            recorder.status("FAILED", "ASK_USER_VALIDATION_FAILED");
                            registerExperienceTask(recorder, "TASK_FAILED");
                            runs.put(runKey, new RuntimeSnapshot(runId, "FAILED", null));
                            finish(lock, owner, sink, null);
                            return;
                        }
                        recorder.status("COMPLETED", null);
                        registerExperienceTask(recorder, "TASK_COMPLETED");
                        runs.put(runKey, new RuntimeSnapshot(runId, "COMPLETED", null));
                        finish(lock, owner, sink, null);
                    } catch (Exception error) {
                        runs.put(runKey, new RuntimeSnapshot(runId, "FAILED", null));
                        finish(lock, owner, sink, error);
                    }
                });
    }

    /** 登记失败不得改变已经完成的用户任务。 */
    private void registerExperienceTask(AgentRunRecorder recorder, String eventType) {
        if (experienceTasks == null) {
            return;
        }
        try {
            experienceTasks.registerTerminal(recorder.userId(), recorder.conversationId(), "MAIN", recorder.runId(),
                    eventType, eventType);
        } catch (RuntimeException error) {
            log.error("经验任务登记失败 runId={} errorType={}", recorder.runId(), error.getClass().getName());
        }
    }

    /** 在图的模型完成事件发出后，再交付对应的工具状态与追问。 */
    static final class RuntimeEventForwarder {
        private final Consumer<NodeOutput> target;
        private final Set<String> ready = new HashSet<>();
        private final Set<String> degraded = new HashSet<>();
        private final List<Map.Entry<String, NodeOutput>> pending = new ArrayList<>();
        private final String runId;
        private final long waitMillis;
        private Disposable timer;
        private long timerGeneration;
        private String questionCallId;
        private boolean closed;
        private boolean awaitingLateCompletion;

        /** 使用默认等待时长建立转发器。 */
        RuntimeEventForwarder(Consumer<NodeOutput> target) {
            this(target, "test", 1000);
        }

        /** 指定运行标识建立转发器，等待时长取默认值。 */
        RuntimeEventForwarder(Consumer<NodeOutput> target, String runId) {
            this(target, runId, 1000);
        }

        /**
         * 建立转发器。
         *
         * @param target 事件交付目标
         * @param runId 本轮运行标识
         * @param waitMillis 排序等待时长
         */
        RuntimeEventForwarder(Consumer<NodeOutput> target, String runId, long waitMillis) {
            this.target = target;
            this.runId = runId;
            this.waitMillis = waitMillis;
        }

        /** 记录本次追问对应的工具调用编号。 */
        synchronized void questionCall(String id) {
            questionCallId = id;
        }

        /** 为追问事件补充真实工具调用标识，实时展示与重连快照使用相同标识。 */
        synchronized NodeOutput questionEvent(NodeOutput event) {
            if (questionCallId == null) {
                return event;
            }
            var data = new LinkedHashMap<String, Object>(event.state().data());
            data.put("toolCallId", questionCallId);
            return NodeOutput.of(event.node(), "main_agent", new OverAllState(data), null);
        }

        /** 交付工具事件；尚未排好序的事件先挂起，等待模型完成事件确认。 */
        synchronized void toolEvent(NodeOutput event) {
            if (closed) {
                return;
            }
            Object raw = event.state().data().get("toolCallId");
            String id = raw instanceof String value ? value : questionCallId;
            if (id == null || ready.contains(id) && pending.isEmpty()) {
                target.accept(event);
                return;
            }
            pending.add(Map.entry(id, event));
            if (timer == null) {
                long generation = ++timerGeneration;
                timer = Schedulers.parallel().schedule(() -> releaseDelayed(generation), waitMillis, TimeUnit.MILLISECONDS);
            }
        }

        /** 处理图事件；模型完成事件负责确认工具事件的先后顺序。 */
        synchronized void graphEvent(NodeOutput event) {
            if (closed) {
                return;
            }
            // 结束事件本身就标志追问已失效，先取消计时器，避免结束后补发过期追问。
            if (event.isEND()) {
                flush();
                target.accept(event);
                return;
            }
            if (event instanceof StreamingOutput<?> streaming && streaming.message() instanceof ToolResponseMessage response) {
                handleToolResponse(response);
            }
            String node = event.node();
            if (node == null || !node.endsWith("message_recording.afterModel")) {
                target.accept(event);
                return;
            }
            Object value = event.state().data().get("messages");
            if (value instanceof List<?> list && !list.isEmpty()
                    && list.getLast() instanceof AssistantMessage assistant) {
                deliverAssistantMessage(event, assistant);
            } else {
                target.accept(event);
            }
        }

        /** 工具已有响应时，尚未送达的追问已经无法再回答。 */
        private void handleToolResponse(ToolResponseMessage response) {
            var finished = response.getResponses().stream()
                    .map(ToolResponseMessage.ToolResponse::id)
                    .collect(Collectors.toSet());
            boolean expiredQuestion = pending.stream()
                    .anyMatch(item -> waitingUserEvent(item.getValue().node()) && finished.contains(item.getKey()));
            if (expiredQuestion) {
                pending.stream()
                        .filter(item -> waitingUserEvent(item.getValue().node()) && finished.contains(item.getKey()))
                        .forEach(item -> {
                            ready.add(item.getKey());
                            degraded.add(item.getKey());
                        });
                target.accept(NodeOutput.of("model_tool_fallback", "main_agent", new OverAllState(Map.of()), null));
            }
            pending.removeIf(item -> waitingUserEvent(item.getValue().node()) && finished.contains(item.getKey()));
            if (!pending.isEmpty()) {
                cancelTimer();
                releaseDelayed(expiredQuestion);
            } else {
                cancelTimer();
            }
            // 同一图流中，工具响应之后才会进入下一轮模型。
            awaitingLateCompletion = false;
        }

        /** 把完整助手消息与等待中的工具调用对齐后交付。 */
        private void deliverAssistantMessage(NodeOutput event, AssistantMessage assistant) {
            // 超时后已经切段；迟到的完整消息不能覆盖新的文字段。
            boolean late = !assistant.getToolCalls().isEmpty() && (awaitingLateCompletion
                    || assistant.getToolCalls().stream().anyMatch(call -> degraded.contains(call.id())));
            // 有待交付事件但没有一个调用 ID 能对应时，不能将该消息校正到当前文字段。
            boolean mismatch = !pending.isEmpty() && !assistant.getToolCalls().isEmpty()
                    && assistant.getToolCalls().stream().noneMatch(call -> pending.stream()
                    .anyMatch(item -> call.id().equals(item.getKey())));
            if (!assistant.getToolCalls().isEmpty()) {
                awaitingLateCompletion = false;
            }
            if (!late && !mismatch) {
                target.accept(event);
                assistant.getToolCalls().forEach(call -> ready.add(call.id()));
            }
            if (mismatch) {
                log.warn("模型完成事件与等待中的工具调用不匹配 runId={}", runId);
            }
            drain();
        }

        /** 交付已经排好序的挂起事件。 */
        private void drain() {
            while (!pending.isEmpty() && ready.contains(pending.getFirst().getKey())) {
                target.accept(pending.removeFirst().getValue());
            }
            if (pending.isEmpty()) {
                cancelTimer();
            }
        }

        /** 等待排序超时后先切段，再放行事件，保证追问可见。 */
        private synchronized void releaseDelayed(long generation) {
            if (closed || generation != timerGeneration) {
                return;
            }
            releaseDelayed(false);
        }

        /** 放行全部挂起事件；首次放行时补发一次分段标记。 */
        private void releaseDelayed(boolean boundarySent) {
            timer = null;
            while (!pending.isEmpty()) {
                String id = pending.getFirst().getKey();
                if (ready.add(id)) {
                    degraded.add(id);
                    log.warn("模型完成事件未及时匹配，已放行工具事件 runId={} toolCallId={}", runId, id);
                    if (!boundarySent) {
                        target.accept(NodeOutput.of("model_tool_fallback", "main_agent",
                                new OverAllState(Map.of("callId", id)), null));
                        boundarySent = true;
                        awaitingLateCompletion = true;
                    }
                }
                target.accept(pending.removeFirst().getValue());
            }
        }

        /** 取消等待计时器并作废本次计时。 */
        private void cancelTimer() {
            timerGeneration++;
            if (timer != null) {
                timer.dispose();
                timer = null;
            }
        }

        /** 结束本轮转发；结束时追问已无法再接收回答。 */
        synchronized void flush() {
            if (closed) {
                return;
            }
            closed = true;
            cancelTimer();
            // 结束时追问已无法再接收回答，不向页面补发过期问题。
            pending.removeIf(item -> waitingUserEvent(item.getValue().node()));
            // 普通工具可能已完成但未等到模型事件；结束前仍需先分段。
            releaseDelayed(false);
        }
    }

    /** 会阻塞等待用户处置的工具。 */
    private static final Set<String> WAITING_USER_TOOLS = Set.of(
            "prepare_purchase_order_draft", "update_purchase_order_draft",
            "submit_purchase_order", "cancel_purchase_order",
            "prepare_sales_order_draft", "update_sales_order_draft",
            "submit_sales_order", "cancel_sales_order",
            "prepare_return_order_draft", "update_return_order_draft",
            "submit_return_order", "cancel_return_order");

    /** 等待用户处置时发出的事件节点。 */
    private static final Set<String> WAITING_USER_EVENTS = Set.of(
            "question", "purchase_draft", "purchase_action", "sales_order_draft", "sales_order_action",
            "return_order_draft", "return_order_action");

    /** 判断工具调用是否会阻塞等待用户处置。 */
    private static boolean waitingUserTool(String toolName) {
        return WAITING_USER_TOOLS.contains(toolName);
    }

    /** 判断事件是否属于等待用户处置的过程；这类事件不能当作过期过程丢弃。 */
    private static boolean waitingUserEvent(String node) {
        return WAITING_USER_EVENTS.contains(node);
    }

    /** 新消息到来时作废尚未确认的草稿或动作，避免旧确认和新消息并存。 */
    private void cancelPendingConfirmation(Checkpoint checkpoint, RunnableConfig config,
                                           long userId, long conversationId) throws Exception {
        var messages = (List<?>) checkpoint.getState().get("messages");
        if (messages == null || messages.isEmpty()
                || !(messages.getLast() instanceof AssistantMessage assistant)
                || assistant.getToolCalls().isEmpty()) {
            return;
        }
        // 采购单已经创建时，不能把确认作废；否则模型会认为用户放弃，而数据库已有采购单。
        if (operationReceipts != null) {
            for (var call : assistant.getToolCalls()) {
                if (!"prepare_purchase_order_draft".equals(call.name())) {
                    continue;
                }
                String key = PurchaseConfirmationKeys.createOperationKey(conversationId, call.id());
                if (operationReceipts.find(userId, BusinessOperationTypes.PURCHASE_ORDER_CREATE, key) != null) {
                    throw new BizException(ErrorCode.STATUS_INVALID.getCode(),
                            "上一采购单已创建，请先继续确认后再发送新消息");
                }
            }
        }
        var responses = assistant.getToolCalls().stream()
                .map(call -> new ToolResponseMessage.ToolResponse(call.id(), call.name(), CANCELLED_MODEL_RESULT))
                .toList();
        // 先作废检查点：即使展示记录写入失败，新消息也不会和旧确认并存。
        agent.getAndCompileGraph().updateState(
                RunnableConfig.builder(config).checkPointId(checkpoint.getId()).build(),
                Map.of("messages", List.of(ToolResponseMessage.builder().responses(responses).build())));
        recordCancelledCalls(assistant.getToolCalls(), userId, conversationId);
    }

    /** 补写被作废调用的展示结果，避免刷新后旧确认卡重新出现。 */
    private void recordCancelledCalls(List<AssistantMessage.ToolCall> calls, long userId, long conversationId) {
        // 新消息的输入行尚未保存，这里取到的仍是上一轮（等待确认的那一轮）的运行标识。
        String runId = messageStore.latestRunId(userId, conversationId);
        if (runId == null || runId.isBlank()) {
            log.warn("待确认调用作废时找不到原轮次，跳过展示记录 conversationId={}", conversationId);
            return;
        }
        String result;
        try {
            var body = new LinkedHashMap<String, Object>();
            body.put("status", "cancelled");
            body.put("message", CANCELLED_DISPLAY_MESSAGE);
            result = mapper.writeValueAsString(body);
        } catch (Exception error) {
            log.warn("待确认调用作废记录序列化失败 conversationId={}", conversationId, error);
            return;
        }
        for (var call : calls) {
            try {
                var content = new LinkedHashMap<String, Object>();
                content.put("callId", call.id());
                content.put("name", call.name());
                content.put("action", OrderToolNames.actionOf(call.name()));
                String orderType = OrderToolNames.orderTypeOf(call.name());
                if (orderType != null) {
                    content.put("orderType", orderType);
                }
                String returnType = text(parseArguments(call.arguments()), "returnType");
                if (!returnType.isBlank()) {
                    content.put("returnType", returnType);
                }
                content.put("result", result);
                messageStore.append(new AiMessage()
                        .setUserId(userId)
                        .setConversationId(conversationId)
                        .setRequestId(runId)
                        .setMessageKey(runId + ":tool-result:" + call.id())
                        .setRole("assistant")
                        .setKind("TOOL_RESULT")
                        .setContent(mapper.writeValueAsString(content)));
            } catch (Exception error) {
                // 展示记录失败不影响用户已经发送的新消息。
                log.warn("待确认调用作废记录写入失败 runId={} callId={}", runId, call.id(), error);
            }
        }
        try {
            // 原轮次不会再有结果，标成已取消，避免长期停在等待用户。
            messageStore.updateRunStatus(userId, conversationId, runId, "CANCELLED", null);
        } catch (Exception error) {
            log.warn("待确认调用作废时更新原轮次状态失败 runId={}", runId, error);
        }
    }

    /** 把停在人工确认节点的工具调用写成一条待确认记录，并推送同一份内容。 */
    private void publishPendingConfirmation(Checkpoint checkpoint, String runId, String runKey,
                                            AgentRunRecorder recorder, FluxSink<NodeOutput> sink) {
        var messages = (List<?>) checkpoint.getState().get("messages");
        if (messages == null || messages.isEmpty()
                || !(messages.getLast() instanceof AssistantMessage assistant)
                || assistant.getToolCalls().isEmpty()) {
            return;
        }
        var call = assistant.getToolCalls().getFirst();
        var content = new LinkedHashMap<String, Object>();
        content.put("callId", call.id());
        content.put("name", call.name());
        content.put("label", labelOf(call.name()));
        content.put("status", "waiting");
        content.put("arguments", call.arguments());
        String event;
        switch (call.name()) {
            case "prepare_sales_order_draft", "update_sales_order_draft" -> {
                event = "sales_order_draft";
                content.put("action", "prepare_sales_order_draft".equals(call.name()) ? "CREATE" : "UPDATE");
                content.put("orderType", "SALES");
            }
            case "submit_sales_order", "cancel_sales_order" -> {
                event = "sales_order_action";
                content.put("action", "submit_sales_order".equals(call.name()) ? "SUBMIT" : "CANCEL");
                content.put("orderType", "SALES");
                var arguments = parseArguments(call.arguments());
                content.put("salesOrderId", text(arguments, "salesOrderId"));
                content.put("orderNo", text(arguments, "orderNo"));
                content.put("reason", text(arguments, "reason"));
            }
            case "prepare_purchase_order_draft", "update_purchase_order_draft" -> {
                event = "purchase_draft";
                content.put("action", "prepare_purchase_order_draft".equals(call.name())
                        ? "CREATE" : "UPDATE");
                content.put("orderType", "PURCHASE");
            }
            case "submit_purchase_order", "cancel_purchase_order" -> {
                event = "purchase_action";
                content.put("action", "submit_purchase_order".equals(call.name()) ? "SUBMIT" : "CANCEL");
                content.put("orderType", "PURCHASE");
                var arguments = parseArguments(call.arguments());
                content.put("purchaseOrderId", text(arguments, "purchaseOrderId"));
                content.put("orderNo", text(arguments, "orderNo"));
                content.put("reason", text(arguments, "reason"));
            }
            case "prepare_return_order_draft", "update_return_order_draft" -> {
                event = "return_order_draft";
                content.put("action", "prepare_return_order_draft".equals(call.name()) ? "CREATE" : "UPDATE");
                content.put("orderType", "RETURN");
                var arguments = parseArguments(call.arguments());
                String returnType = text(arguments, "returnType");
                if (!returnType.isBlank()) {
                    content.put("returnType", returnType);
                }
                String returnOrderId = text(arguments, "returnOrderId");
                if (!returnOrderId.isBlank()) {
                    content.put("returnOrderId", returnOrderId);
                }
            }
            case "submit_return_order", "cancel_return_order" -> {
                event = "return_order_action";
                content.put("action", "submit_return_order".equals(call.name()) ? "SUBMIT" : "CANCEL");
                content.put("orderType", "RETURN");
                var arguments = parseArguments(call.arguments());
                String returnOrderId = text(arguments, "returnOrderId");
                content.put("returnOrderId", returnOrderId);
                content.put("orderNo", text(arguments, "orderNo"));
                content.put("reason", text(arguments, "reason"));
                putReturnType(content, returnOrderId);
            }
            case "ask_user" -> {
                event = "question";
                content.put("questionRequestId", call.id());
                content.put("toolCallId", call.id());
                content.put("questions", parseArguments(call.arguments()).get("questions"));
            }
            default -> {
                return;
            }
        }
        try {
            // 人工确认发生在工具节点之前，必须先保存同一条模型消息的正文。
            recorder.assistantBeforeConfirmation(assistant);
        } catch (Exception error) {
            // 正文保存失败不能阻止待确认工具本身保存和展示。
            log.warn("待确认正文写入失败 runId={} callId={}", runId, call.id(), error);
        }
        // 模型完成钩子可能缺席或被降级丢弃；确认前补发完整正文，由事件转换层按调用编号去重。
        if (assistant.getText() != null && !assistant.getText().isBlank()) {
            sink.next(NodeOutput.of("confirmation_text", "main_agent", new OverAllState(
                    Map.of("callId", call.id(), "text", assistant.getText())), null));
        }
        try {
            String[] parts = runKey.split(":");
            messageStore.append(new AiMessage()
                    .setUserId(Long.parseLong(parts[0]))
                    .setConversationId(Long.parseLong(parts[1]))
                    .setRequestId(runId)
                    .setMessageKey(runId + ":tool:" + call.id())
                    .setRole("assistant")
                    .setKind("TOOL_CALL")
                    .setContent(mapper.writeValueAsString(content)));
        } catch (Exception error) {
            log.warn("待确认工具调用写入失败 runId={} callId={}", runId, call.id(), error);
        }
        recorder.traceToolCall(call.id(), call.name(), call.arguments());
        sink.next(NodeOutput.of(event, "main_agent", new OverAllState(content), null));
    }

    /** 动作事件补齐退货方向，避免提醒退化为通用“退货单”。 */
    private void putReturnType(Map<String, Object> content, String returnOrderId) {
        if (returnOrders == null || returnOrderId == null || returnOrderId.isBlank()) {
            return;
        }
        try {
            ReturnOrderDetailVo detail = returnOrders.getDetail(Long.parseLong(returnOrderId.trim()));
            if (detail != null && detail.getReturnType() != null && !detail.getReturnType().isBlank()) {
                content.put("returnType", detail.getReturnType());
            }
        } catch (RuntimeException error) {
            log.warn("退货动作读取退货方向失败 returnOrderId={}", returnOrderId, error);
        }
    }

    /** 待确认工具的中文动作名。 */
    private String labelOf(String name) {
        return switch (name) {
            case "prepare_sales_order_draft" -> "创建销售草稿单";
            case "update_sales_order_draft" -> "修改销售草稿单";
            case "submit_sales_order" -> "提交销售单";
            case "cancel_sales_order" -> "取消销售单";
            case "prepare_purchase_order_draft" -> "创建采购草稿单";
            case "update_purchase_order_draft" -> "修改采购草稿单";
            case "submit_purchase_order" -> "提交采购单";
            case "cancel_purchase_order" -> "取消采购单";
            case "prepare_return_order_draft" -> "创建退货草稿单";
            case "update_return_order_draft" -> "修改退货草稿单";
            case "submit_return_order" -> "提交退货单";
            case "cancel_return_order" -> "取消退货单";
            case "ask_user" -> "补充信息";
            default -> name;
        };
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
            log.warn("待确认工具参数解析失败 raw={}", raw, error);
            return Map.of();
        }
    }

    /** 读取参数中的文本字段，缺失时返回空串。 */
    private String text(Map<String, Object> values, String key) {
        Object value = values.get(key);
        return value == null ? "" : String.valueOf(value);
    }

    /** 只处理最后一条尚未获得结果的工具调用消息。 */
    private boolean hasPendingToolCalls(Checkpoint checkpoint) {
        var messages = (List<?>) checkpoint.getState().get("messages");
        return "_AGENT_TOOL_".equals(checkpoint.getNextNodeId()) && messages != null && !messages.isEmpty()
                && messages.getLast() instanceof AssistantMessage last && !last.getToolCalls().isEmpty();
    }

    /** 补写结果后若启动失败，下次继续不重复追加同一工具结果。 */
    private boolean hasInterruptedToolResult(Checkpoint checkpoint) {
        var messages = (List<?>) checkpoint.getState().get("messages");
        if (messages == null || messages.size() < 2
                || !(messages.getLast() instanceof ToolResponseMessage response)
                || !(messages.get(messages.size() - 2) instanceof AssistantMessage assistant)
                || assistant.getToolCalls().isEmpty()) {
            return false;
        }
        return response.getResponses().size() == assistant.getToolCalls().size()
                && assistant.getToolCalls().stream().allMatch(call -> response.getResponses().stream().anyMatch(item ->
                call.id().equals(item.id()) && call.name().equals(item.name())
                        && item.responseData().contains(INTERRUPTED_MARKER)));
    }

    /**
     * 在内部流真正结束后释放锁，再通知外部订阅者。
     *
     * @param lock 会话执行锁
     * @param owner 本次锁持有者标识
     * @param sink 外部事件出口
     * @param error 失败原因；为空表示正常结束
     */
    private void finish(RLock lock, long owner, FluxSink<NodeOutput> sink, Throwable error) {
        lock.unlockAsync(owner).whenComplete((ignored, unlockFailure) -> {
            if (unlockFailure != null) {
                log.error("主智能体执行结束后释放会话锁失败", unlockFailure);
            }
            if (error != null) {
                sink.error(error);
            } else if (unlockFailure != null) {
                sink.error(unlockFailure);
            } else {
                sink.complete();
            }
        });
    }
}
