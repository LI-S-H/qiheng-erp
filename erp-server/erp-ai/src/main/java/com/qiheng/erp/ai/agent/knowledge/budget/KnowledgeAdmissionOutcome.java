package com.qiheng.erp.ai.agent.knowledge.budget;

import com.qiheng.erp.ai.agent.knowledge.context.KnowledgeOmissionState;

/**
 * 预算准入后的运行时结果与懒更新后的省略记录。
 */
public record KnowledgeAdmissionOutcome<T> (T runtime, KnowledgeOmissionState omissionState) {
}
