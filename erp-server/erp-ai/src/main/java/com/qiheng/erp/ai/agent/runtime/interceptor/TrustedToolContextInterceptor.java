package com.qiheng.erp.ai.agent.runtime.interceptor;

import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolCallResponse;
import com.alibaba.cloud.ai.graph.agent.interceptor.ToolInterceptor;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.ai.agent.analysis.AnalysisTaskContext;
import com.qiheng.erp.ai.capability.python.AnalysisResultTool;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;

import java.util.HashMap;

import com.qiheng.erp.ai.capability.python.PythonTaskContext;
/**
 * 将服务端身份注入工具上下文，避免依赖工具执行线程的登录信息。
 *
 * @author Li
 * @since 2026-10-27
 */
public final class TrustedToolContextInterceptor extends ToolInterceptor {

    /**
     * 把服务端身份、任务对象与事件通道写入工具上下文。
     *
     * @param request 本次工具调用请求
     * @param handler 后续拦截器与工具的执行链
     * @return 工具执行结果
     */
    @Override
    public ToolCallResponse interceptToolCall(ToolCallRequest request, ToolCallHandler handler) {
        AgentToolContext trusted = (AgentToolContext) request.getExecutionContext().orElseThrow()
                .config().metadata(AgentToolContext.TRUSTED_CONTEXT).orElseThrow();
        var context = new HashMap<>(request.getContext());
        context.put(AgentToolContext.CONTEXT_KEY, trusted);
        // 当前轮次只能从服务端运行配置中获取。
        context.remove(AgentToolContext.CURRENT_RUN_ID);
        request.getExecutionContext().orElseThrow().config().metadata("runId")
                .ifPresent(value -> context.put(AgentToolContext.CURRENT_RUN_ID, value));
        // 任务对象只从服务端运行配置注入，不接受外部上下文冒充。
        context.remove(PythonTaskContext.CONTEXT_KEY);
        request.getExecutionContext().orElseThrow().config().metadata(PythonTaskContext.CONTEXT_KEY)
                .ifPresent(value -> context.put(PythonTaskContext.CONTEXT_KEY, value));
        // 当前分析任务 ID 仅接受服务端运行配置，避免模型传入的上下文冒充。
        context.remove(AnalysisResultTool.CONTEXT_TASK_ID);
        request.getExecutionContext().orElseThrow().config().metadata(AnalysisResultTool.CONTEXT_TASK_ID)
                .ifPresent(value -> context.put(AnalysisResultTool.CONTEXT_TASK_ID, value));
        // 指标知识只从服务端运行元数据传递，不接受模型自行提供或覆盖。
        context.remove(MetricKnowledgeRuntime.METADATA_KEY);
        request.getExecutionContext().orElseThrow().config().metadata(MetricKnowledgeRuntime.METADATA_KEY)
                .ifPresent(value -> context.put(MetricKnowledgeRuntime.METADATA_KEY, value));
        // 领域知识同样只从服务端配置元数据传递，禁止模型参数伪造或覆盖。
        context.remove(DomainKnowledgeRuntime.METADATA_KEY);
        request.getExecutionContext().orElseThrow().config().metadata(DomainKnowledgeRuntime.METADATA_KEY)
                .ifPresent(value -> context.put(DomainKnowledgeRuntime.METADATA_KEY, value));
        // 操作流程知识只由主智能体服务端运行元数据传递，分析/SQL/报告不注入。
        context.remove(ProcessKnowledgeRuntime.METADATA_KEY);
        request.getExecutionContext().orElseThrow().config().metadata(ProcessKnowledgeRuntime.METADATA_KEY)
                .ifPresent(value -> context.put(ProcessKnowledgeRuntime.METADATA_KEY, value));
        // 框架复制构建器不会保留执行上下文，后续拦截器仍需读取恢复配置。
        return handler.call(ToolCallRequest.builder(request)
                .context(context).executionContext(request.getExecutionContext().orElseThrow()).build());
    }

    /** 提供拦截器在主智能体中的名称。 */
    @Override
    public String getName() {
        return "trusted_tool_context";
    }
}
