package com.qiheng.erp.ai.agent.knowledge.tool;

/**
 * 三类知识搜索工具统一结果状态与固定对模型文案。
 */
public enum KnowledgeToolStatus {
    OK,
    ALREADY_PRESENT,
    NO_HIT,
    ERROR;

    public static final String ALREADY_PRESENT_MESSAGE = "对应知识已在当前上下文或前文中存在，无需重复查看。";
    public static final String NO_HIT_MESSAGE = "当前搜索未搜寻到对应知识。";
    public static final String ERROR_MESSAGE = "当前知识检索服务暂时不可用，请稍后重试。";
}
