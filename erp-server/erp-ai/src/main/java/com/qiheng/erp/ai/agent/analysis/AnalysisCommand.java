package com.qiheng.erp.ai.agent.analysis;

import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricKnowledgeRuntime;
import com.qiheng.erp.ai.shared.context.AgentToolContext;

/**
 * 一次分析任务的可信输入。
 *
 * @param goal              分析目标
 * @param context           已确认的业务背景，可为空
 * @param identity          服务端确认的客户身份
 * @param progress          进度回调，可为空
 * @param metricKnowledge   指标知识运行时，可为空
 * @param domainKnowledge   领域知识运行时，可为空
 */
public record AnalysisCommand(String goal, String context, AgentToolContext identity, AnalysisProgress progress,
                              MetricKnowledgeRuntime metricKnowledge, DomainKnowledgeRuntime domainKnowledge) {

    /** 兼容旧调用方，不携带领域知识。 */
    public AnalysisCommand(String goal, String context, AgentToolContext identity, AnalysisProgress progress,
                           MetricKnowledgeRuntime metricKnowledge) {
        this(goal, context, identity, progress, metricKnowledge, null);
    }

    /** 兼容更早调用方。 */
    public AnalysisCommand(String goal, String context, AgentToolContext identity, AnalysisProgress progress) {
        this(goal, context, identity, progress, null, null);
    }
}
