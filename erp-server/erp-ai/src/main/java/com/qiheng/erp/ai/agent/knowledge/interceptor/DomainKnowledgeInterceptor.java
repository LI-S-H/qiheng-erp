package com.qiheng.erp.ai.agent.knowledge.interceptor;

import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelInterceptor;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;
import org.springframework.ai.chat.messages.SystemMessage;

/**
 * 在模型请求前把领域知识区附加到 System Message，不改写 USER_INPUT，也不进入摘要历史。
 */
public final class DomainKnowledgeInterceptor extends ModelInterceptor {

    private final String agentType;

    public DomainKnowledgeInterceptor(String agentType) {
        this.agentType = agentType;
    }

    @Override
    public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
        Object raw = request.getContext() == null ? null
                : request.getContext().get(DomainKnowledgeRuntime.METADATA_KEY);
        if (!(raw instanceof DomainKnowledgeRuntime runtime)) {
            return handler.call(request);
        }
        DomainKnowledgeRuntime viewed = agentType == null || agentType.equals(runtime.agentType())
                ? runtime : runtime.forAgent(agentType);
        String knowledge = viewed.rendered().text();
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
        return "domain_knowledge";
    }
}
