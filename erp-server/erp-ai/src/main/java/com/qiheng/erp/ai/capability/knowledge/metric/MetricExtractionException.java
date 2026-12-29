package com.qiheng.erp.ai.capability.knowledge.metric;

/** 指标提取模型失败或输出不符合结构约束。 */
public class MetricExtractionException extends RuntimeException {
    public MetricExtractionException(String message) {
        super(message);
    }

    public MetricExtractionException(String message, Throwable cause) {
        super(message, cause);
    }
}
