package com.qiheng.erp.ai.agent.main.config;

import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.Hook;
import com.alibaba.cloud.ai.graph.agent.hook.hip.HumanInTheLoopHook;
import com.alibaba.cloud.ai.graph.agent.hook.hip.ToolConfig;
import com.alibaba.cloud.ai.graph.agent.hook.skills.ReadSkillTool;
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisSaver;
import com.alibaba.cloud.ai.graph.skills.registry.SkillRegistry;
import com.qiheng.erp.ai.agent.main.MainAgentService;
import com.qiheng.erp.ai.agent.main.MessageRecordingHook;
import com.qiheng.erp.ai.agent.main.AskUserValidationHook;
import com.qiheng.erp.ai.agent.main.OrderToolPermissionHook;
import com.qiheng.erp.ai.agent.runtime.context.ContextCompressionFactory;
import com.qiheng.erp.ai.capability.experience.ExperienceInjectionFactory;
import com.qiheng.erp.ai.capability.experience.ExperienceTaskService;
import com.qiheng.erp.ai.capability.experience.SearchExperienceToolFactory;
import com.qiheng.erp.ai.agent.analysis.AnalysisProgressContextInterceptor;
import com.qiheng.erp.ai.agent.report.ReportProgressContextInterceptor;
import com.qiheng.erp.ai.agent.runtime.interceptor.ToolRecordingInterceptor;
import com.qiheng.erp.ai.agent.runtime.interceptor.ToolJsonInterceptor;
import java.util.ArrayList;
import java.util.List;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.runtime.interceptor.TrustedToolContextInterceptor;
import com.qiheng.erp.ai.agent.runtime.interceptor.BusinessGraphInterceptor;
import com.qiheng.erp.ai.business.order.purchase.CancelPurchaseOrderTool;
import com.qiheng.erp.ai.business.order.purchase.SubmitPurchaseOrderTool;
import com.qiheng.erp.ai.business.order.purchase.PurchaseOrderDraftTool;
import com.qiheng.erp.ai.business.order.purchase.UpdatePurchaseOrderDraftTool;
import com.qiheng.erp.ai.business.order.confirmation.OrderConfirmationService;
import com.qiheng.erp.ai.business.order.purchase.PurchaseOrderConfirmationStrategy;
import com.qiheng.erp.common.operation.BizOperationReceiptStore;
import com.qiheng.erp.purchase.service.IPurchaseOrderService;
import com.qiheng.erp.ai.business.order.returnorder.ReturnOrderConfirmationStrategy;
import com.qiheng.erp.ai.business.order.sales.SalesOrderConfirmationStrategy;
import com.qiheng.erp.ai.business.order.returnorder.CancelReturnOrderTool;
import com.qiheng.erp.ai.business.order.returnorder.ReturnOrderDraftTool;
import com.qiheng.erp.ai.business.order.returnorder.SubmitReturnOrderTool;
import com.qiheng.erp.ai.business.order.returnorder.UpdateReturnOrderDraftTool;
import com.qiheng.erp.ai.business.order.sales.CancelSalesOrderTool;
import com.qiheng.erp.ai.business.order.sales.SalesOrderDraftTool;
import com.qiheng.erp.ai.business.order.sales.SubmitSalesOrderTool;
import com.qiheng.erp.ai.business.order.returnorder.ReturnableItemQueryService;
import com.qiheng.erp.ai.business.order.returnorder.ReturnableItemTool;
import com.qiheng.erp.returnorder.service.IReturnOrderService;
import com.qiheng.erp.security.service.LoginUserService;
import com.qiheng.erp.ai.business.order.sales.UpdateSalesOrderDraftTool;
import com.qiheng.erp.ai.capability.knowledge.BusinessGraphProvider;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiConversationMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.business.conversation.ConversationExecutionLock;
import com.qiheng.erp.ai.business.conversation.ConversationMessageStore;
import com.qiheng.erp.ai.capability.dataset.ReadDatasetTool;
import com.qiheng.erp.ai.capability.dataset.ListDatasetsTool;
import com.qiheng.erp.ai.capability.python.AnalysisResultTool;
import com.qiheng.erp.ai.capability.sql.SqlQueryTool;
import com.qiheng.erp.ai.agent.analysis.AnalysisTool;
import com.qiheng.erp.ai.agent.report.ReportTool;
import com.qiheng.erp.ai.agent.main.clarification.AskUserTool;
import com.qiheng.erp.ai.agent.main.clarification.ClarificationConfirmationService;
import com.qiheng.erp.ai.agent.knowledge.interceptor.MetricKnowledgeInterceptor;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricKnowledgeService;
import com.qiheng.erp.ai.agent.knowledge.hook.MetricStateHook;
import com.qiheng.erp.ai.agent.knowledge.interceptor.DomainKnowledgeInterceptor;
import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeService;
import com.qiheng.erp.ai.agent.knowledge.hook.DomainStateHook;
import com.qiheng.erp.ai.agent.knowledge.hook.ProcessStateHook;
import com.qiheng.erp.ai.agent.knowledge.interceptor.ProcessKnowledgeInterceptor;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.hook.KnowledgeOmissionStateHook;
import com.qiheng.erp.ai.agent.knowledge.tool.ReadDomainKnowledgeTool;
import com.qiheng.erp.ai.agent.knowledge.tool.SearchDomainKnowledgeTool;
import com.qiheng.erp.ai.capability.skill.SkillIndexInterceptor;
import com.qiheng.erp.ai.capability.skill.ReadSkillFileTool;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Conditional;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import com.qiheng.erp.common.mq.SystemExceptionMqPublisher;

import com.qiheng.erp.ai.infrastructure.config.condition.AiModelEnabledCondition;
import com.qiheng.erp.ai.infrastructure.config.condition.AiSqlEnabledCondition;
import com.qiheng.erp.ai.agent.analysis.AnalysisProgressContextInterceptor;
import com.qiheng.erp.ai.agent.main.AskUserValidationHook;
import com.qiheng.erp.ai.agent.main.MessageRecordingHook;
import com.qiheng.erp.ai.agent.main.OrderToolPermissionHook;
import com.qiheng.erp.ai.agent.report.ReportProgressContextInterceptor;
import com.qiheng.erp.ai.capability.knowledge.BusinessGraphProvider;
/**
 * 绑定现有工具与检查点，供内部应用服务流式调用。
 *
 * @author Li
 * @since 2026-10-27
 */
@Configuration(proxyBeanMethods = false)
@Conditional({AiModelEnabledCondition.class, AiSqlEnabledCondition.class})
public class MainAgentConfiguration {
    @Autowired(required = false)
    private SystemExceptionMqPublisher publisher;
    @Autowired(required = false)
    private ReportTool reportTool;
    @Autowired(required = false)
    private ContextCompressionFactory compression;
    @Autowired(required = false)
    private ExperienceInjectionFactory experienceInjection;
    @Autowired(required = false)
    private SearchExperienceToolFactory experienceTools;
    @Autowired(required = false)
    private SearchDomainKnowledgeTool domainSearchTool;
    @Autowired(required = false)
    private ReadDomainKnowledgeTool domainReadTool;
    @Autowired(required = false)
    private com.qiheng.erp.ai.agent.knowledge.tool.SearchMetricKnowledgeTool metricSearchTool;
    @Autowired(required = false)
    private com.qiheng.erp.ai.agent.knowledge.tool.SearchProcessKnowledgeTool processSearchTool;
    @Autowired(required = false)
    private com.qiheng.erp.ai.agent.knowledge.guard.ProcessKnowledgeGuard processGuard;
    @Autowired(required = false)
    private AiAgentTraceMapper traceMapper;

    /**
     * 不挂载技能注册表的兼容入口，供测试和内部构造使用。
     *
     * @param model 主智能体模型
     * @param saver 检查点存储
     * @param sql SQL 查询工具
     * @param dataset 数据集读取工具
     * @param businessGraph 业务图谱
     * @param clarification 追问服务
     * @param datasetList 数据集列表工具
     * @param results 分析结果工具
     * @param analysisTool 分析任务工具
     * @return 主智能体图
     * @throws IOException 提示词读取失败
     */
    public ReactAgent mainAgent(ChatModel model, RedisSaver saver, SqlQueryTool sql, ReadDatasetTool dataset,
                                BusinessGraphProvider businessGraph,
                                ListDatasetsTool datasetList, AnalysisResultTool results, AnalysisTool analysisTool)
            throws IOException {
        return mainAgent(model, saver, sql, dataset, businessGraph, datasetList, results,
                analysisTool, null, null, null, null);
    }

    /**
     * 组装主智能体；工具、拦截器与检查点在这里一次性绑定。
     *
     * @param model 主智能体模型
     * @param saver 检查点存储
     * @param sql SQL 查询工具
     * @param dataset 数据集读取工具
     * @param businessGraph 业务图谱
     * @param clarification 追问服务
     * @param datasetList 数据集列表工具
     * @param results 分析结果工具
     * @param analysisTool 分析任务工具
     * @param skills 主智能体技能注册表
     * @param skillFileTool 主智能体读取技能支持文件的工具
     * @return 主智能体图
     * @throws IOException 提示词读取失败
     */
    @Bean
    public ReactAgent mainAgent(@Qualifier("proChatModel") ChatModel model, RedisSaver saver,
                                SqlQueryTool sql, ReadDatasetTool dataset, BusinessGraphProvider businessGraph,
                                ListDatasetsTool datasetList,
                                AnalysisResultTool results, AnalysisTool analysisTool,
                                @Qualifier("mainSkillRegistry") SkillRegistry skills,
                                @Qualifier("mainReadSkillFileTool") ReadSkillFileTool skillFileTool,
                                IReturnOrderService returnOrders, LoginUserService users)
            throws IOException {
        String prompt = new ClassPathResource("prompts/main-agent.md").getContentAsString(StandardCharsets.UTF_8);
        var tools = new ArrayList<Object>(List.of(sql, dataset, datasetList, results, analysisTool,
                new AskUserTool()));
        // 采购单与销售单工具只声明参数结构；实际执行由人工确认节点接管。
        tools.add(new PurchaseOrderDraftTool());
        tools.add(new UpdatePurchaseOrderDraftTool());
        tools.add(new SubmitPurchaseOrderTool());
        tools.add(new CancelPurchaseOrderTool());
        tools.add(new SalesOrderDraftTool());
        tools.add(new UpdateSalesOrderDraftTool());
        tools.add(new SubmitSalesOrderTool());
        tools.add(new CancelSalesOrderTool());
        tools.add(new ReturnOrderDraftTool());
        tools.add(new UpdateReturnOrderDraftTool());
        tools.add(new SubmitReturnOrderTool());
        tools.add(new CancelReturnOrderTool());
        if (returnOrders != null && users != null) {
            tools.add(new ReturnableItemTool(new ReturnableItemQueryService(returnOrders, users)));
        }
        if (skillFileTool != null) {
            tools.add(skillFileTool);
        }
        if (reportTool != null) {
            tools.add(reportTool);
        }
        if (experienceTools != null) {
            tools.add(experienceTools.create("MAIN"));
        }
        if (domainSearchTool != null) {
            tools.add(domainSearchTool);
        }
        if (domainReadTool != null) {
            tools.add(domainReadTool);
        }
        if (metricSearchTool != null) {
            tools.add(metricSearchTool);
        }
        if (processSearchTool != null) {
            tools.add(processSearchTool);
        }
        var hooks = new ArrayList<Hook>();
        hooks.add(new MetricStateHook());
        hooks.add(new DomainStateHook());
        hooks.add(new ProcessStateHook());
        hooks.add(new KnowledgeOmissionStateHook());
        hooks.add(new MessageRecordingHook());
        // 测试直接构造配置时不注入压缩工厂，保持原有行为。
        if (compression != null) {
            hooks.add(compression.create());
        }
        if (experienceInjection != null) {
            hooks.add(experienceInjection.create("MAIN"));
        }
        // 采购与销售的草稿、提交、取消共用一个确认节点，避免重复注册同名节点。
        hooks.add(HumanInTheLoopHook.builder()
                .approvalOn("prepare_purchase_order_draft", ToolConfig.builder().build())
                .approvalOn("update_purchase_order_draft", ToolConfig.builder().build())
                .approvalOn("submit_purchase_order", ToolConfig.builder().build())
                .approvalOn("cancel_purchase_order", ToolConfig.builder().build())
                .approvalOn("prepare_sales_order_draft", ToolConfig.builder().build())
                .approvalOn("update_sales_order_draft", ToolConfig.builder().build())
                .approvalOn("submit_sales_order", ToolConfig.builder().build())
                .approvalOn("cancel_sales_order", ToolConfig.builder().build())
                .approvalOn("prepare_return_order_draft", ToolConfig.builder().build())
                .approvalOn("update_return_order_draft", ToolConfig.builder().build())
                .approvalOn("submit_return_order", ToolConfig.builder().build())
                .approvalOn("cancel_return_order", ToolConfig.builder().build())
                .approvalOn("ask_user", ToolConfig.builder().build())
                .build());
        // AFTER_MODEL Hook 按 order 倒序执行：校验 100 > 订单权限 90 > HITL 0 > 记录 -100，保证校验先于 HITL。
        hooks.add(new AskUserValidationHook(new ObjectMapper()));
        if (users != null && returnOrders != null) {
            hooks.add(new OrderToolPermissionHook(users, returnOrders));
        }
        if (processGuard != null) {
            hooks.add(new com.qiheng.erp.ai.agent.knowledge.hook.ProcessKnowledgeGuardHook(processGuard,
                    new ObjectMapper(), traceMapper));
        }
        var builder = ReactAgent.builder().name("main_agent").model(mainModel(model)).systemPrompt(prompt)
                .methodTools(tools.toArray())
                .hooks(hooks)
                .interceptors(new TrustedToolContextInterceptor(), new ToolRecordingInterceptor(),
                        new AnalysisProgressContextInterceptor(), new ReportProgressContextInterceptor(),
                        new ToolJsonInterceptor(new ObjectMapper(), publisher),
                        new BusinessGraphInterceptor(businessGraph),
                        new MetricKnowledgeInterceptor(MetricKnowledgeRuntime.AGENT_MAIN),
                        new DomainKnowledgeInterceptor(DomainKnowledgeRuntime.AGENT_MAIN),
                        new ProcessKnowledgeInterceptor(ProcessKnowledgeRuntime.AGENT_MAIN));
        if (skills != null) {
            builder.interceptors(new SkillIndexInterceptor(skills));
            builder.tools(ReadSkillTool.createReadSkillToolCallback(skills, ""));
        }
        return builder.saver(saver).releaseThread(false).build();
    }

    /** 主智能体串行调用工具，避免同一轮出现多个独立追问。 */
    private ChatModel mainModel(ChatModel model) {
        if (!(model instanceof OpenAiChatModel openAi)) {
            return model;
        }
        var options = ((OpenAiChatOptions) openAi.getDefaultOptions()).copy();
        options.setParallelToolCalls(false);
        return openAi.mutate().defaultOptions(options).build();
    }

    /**
     * 组装单据确认结果的恢复入口。
     *
     * @param mainAgent 主智能体图
     * @param saver 检查点存储
     * @param runs 主智能体运行入口
     * @param conversations 会话数据访问
     * @param users 登录用户查询
     * @param mapper JSON 序列化组件
     * @param messages 会话消息存储
     * @return 单据确认服务
     */
    @Bean
    public OrderConfirmationService orderConfirmationService(ReactAgent mainAgent, RedisSaver saver,
                                                            MainAgentService runs,
                                                            AiConversationMapper conversations,
                                                            LoginUserService users, ObjectMapper mapper,
                                                            ConversationMessageStore messages,
                                                            BizOperationReceiptStore operationReceipts,
                                                            IPurchaseOrderService purchaseOrders,
                                                            ObjectProvider<com.qiheng.erp.ai.agent.knowledge.guard.ProcessKnowledgeGuard> processGuard,
                                                            AiAgentTraceMapper traceMapper) {
        return new OrderConfirmationService(mainAgent, saver, runs, conversations, users, mapper, messages,
                List.of(new SalesOrderConfirmationStrategy(), new PurchaseOrderConfirmationStrategy(),
                new ReturnOrderConfirmationStrategy()), operationReceipts, purchaseOrders,
                processGuard.getIfAvailable(), traceMapper);
    }

    /**
     * 组装主智能体服务。
     *
     * @param mainAgent 主智能体图
     * @param saver 检查点存储
     * @param conversations 会话数据访问
     * @param users 用户数据访问
     * @param locks 会话执行锁
     * @param messages 消息存储
     * @param mapper JSON 序列化组件
     * @param traceMapper 智能体流水写入通道
     * @return 主智能体服务
     */
    @Bean
    public MainAgentService mainAgentService(ReactAgent mainAgent, RedisSaver saver, AiConversationMapper conversations,
                                             LoginUserService users, ConversationExecutionLock locks,
                                             ConversationMessageStore messages, ObjectMapper mapper,
                                             AiAgentTraceMapper traceMapper, IReturnOrderService returnOrders,
                                             ExperienceTaskService experienceTasks,
                                             BizOperationReceiptStore operationReceipts,
                                             ObjectProvider<MetricKnowledgeService> metricKnowledge,
                                             ObjectProvider<DomainKnowledgeService> domainKnowledge,
                                             ObjectProvider<com.qiheng.erp.ai.capability.knowledge.process.ProcessKnowledgeService> processKnowledge) {
        return new MainAgentService(mainAgent, saver, conversations, users, locks, messages, mapper, traceMapper,
                returnOrders, experienceTasks, operationReceipts, metricKnowledge.getIfAvailable(),
                domainKnowledge.getIfAvailable(), processKnowledge.getIfAvailable());
    }

    /**
     * 组装追问答案的检查点入口。
     *
     * @param mainAgent 主智能体图
     * @param saver 检查点存储
     * @param runs 主智能体运行入口
     * @param conversations 会话数据访问
     * @param users 登录用户查询
     * @param mapper JSON 序列化组件
     * @return 追问确认服务
     */
    @Bean
    public ClarificationConfirmationService clarificationConfirmationService(ReactAgent mainAgent, RedisSaver saver,
                                                                              MainAgentService runs,
                                                                              AiConversationMapper conversations,
                                                                              LoginUserService users,
                                                                              ObjectMapper mapper) {
        return new ClarificationConfirmationService(mainAgent, saver, runs, conversations, users, mapper);
    }
}
