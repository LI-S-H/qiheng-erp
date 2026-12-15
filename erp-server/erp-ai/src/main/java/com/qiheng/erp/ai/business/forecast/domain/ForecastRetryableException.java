package com.qiheng.erp.ai.business.forecast.domain;

/**
 * 预测任务在登记或状态确认时出现短暂不一致，调用方可以原样重试。
 *
 * <p>典型场景是插入撞活动指纹唯一键后，活动任务恰好结束；此时既不能复用更早的成功结果，
 * 也没有可确认的任务 ID，只能让本次请求整体重试。</p>
 *
 * @author Li
 * @since 2026-12-08
 */
public class ForecastRetryableException extends RuntimeException {
    public ForecastRetryableException(String message) {
        super(message);
    }
}