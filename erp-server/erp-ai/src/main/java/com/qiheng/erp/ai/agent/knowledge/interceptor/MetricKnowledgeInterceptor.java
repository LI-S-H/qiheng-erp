package com.qiheng.erp.ai.agent.knowledge.interceptor;

import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelInterceptor;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;
import org.springframework.ai.chat.messages.SystemMessage;

/**
 * 每次模型请求前按当前智能体模板把指标知识区附加到系统消息。
 *
 * <p>知识区不写入会话消息历史，不进入摘要模型，也不会在 ReAct 循环中反复追加消息；
 * 唯一事实来源是 State 的 metricContext Map。</p>
 */
public final class MetricKnowledgeInterceptor extends ModelInterceptor {

    private final String agentType;

    public MetricKnowledgeInterceptor(String agentType) {
        this.agentType = agentType;
    }

    @Override
    public ModelResponse interceptModel(ModelRequest request, ModelCallHandler handler) {
        Object raw = request.getContext() == null ? null
                : request.getContext().get(MetricKnowledgeRuntime.METADATA_KEY);
        if (!(raw instanceof MetricKnowledgeRuntime runtime)) {
            return handler.call(request);
        }
        MetricKnowledgeRuntime viewed = agentType == null || agentType.equals(runtime.agentType())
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
        return "metric_knowledge";
    }
}
