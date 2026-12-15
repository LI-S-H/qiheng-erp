package com.qiheng.erp.ai.business.forecast.domain;

/** 预测任务的持久化状态；活动状态用于对相同指纹去重。 */
public enum ForecastTaskStatus {
    PENDING,
    RUNNING,
    COMPLETED,
    INSUFFICIENT_DATA,
    FAILED,
    TIMEOUT
}
