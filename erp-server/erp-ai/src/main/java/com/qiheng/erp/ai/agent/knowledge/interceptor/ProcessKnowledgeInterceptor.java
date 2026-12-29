package com.qiheng.erp.ai.agent.knowledge.interceptor;

import com.alibaba.cloud.ai.graph.agent.interceptor.ModelCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelInterceptor;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;
import org.springframework.ai.chat.messages.SystemMessage;

/**
 * 模型请求前把操作流程知识区附加到主智能体 System Message。
 *
 * <p>仅主智能体生效；分析、SQL 子图与报告智能体不注册也不注入流程知识。
 * 不改写 USER_INPUT，也不进入摘要历史。</p>
 */
public final class ProcessKnowledgeInterceptor extends ModelInterceptor {

    private final String agentType;

    public ProcessKnowledgeInterceptor(String agentType) {
        this.agentType = agentType;
    }

    @Override
    public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
        if (agentType != null && !ProcessKnowledgeRuntime.AGENT_MAIN.equals(agentType)) {
            return handler.call(request);
        }
        Object raw = request.getContext() == null ? null
                : request.getContext().get(ProcessKnowledgeRuntime.METADATA_KEY);
        if (!(raw instanceof ProcessKnowledgeRuntime runtime) || !runtime.isMainAgent()) {
            return handler.call(request);
        }
        String knowledge = runtime.rendered().text();
        if (knowledge == null || knowledge.isBlank()) {
            return handler.call(request);
        }
        String instruction = request.getSystemMessage() == null ? "" : request.getSystemMessage().getText();
        if (instruction != null && instruction.contains(knowledge)) {
            return handler.call(request);
        }
        String combined = (instruction == null || instruction.isBlank() ? "" : instruction + "\n\n") + knowledge;
        return handler.call(ModelRequest.builder(request)
                .systemMessage(new SystemMessage(combined))
                .build());
    }

    @Override
    public String getName() {
        return "process_knowledge";
    }
}
