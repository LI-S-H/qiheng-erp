package com.qiheng.erp.ai.capability.python;

/** 分析沙箱创建、健康检查或租约失效；旧容器不会被归还复用。 */
public final class AnalysisSandboxUnavailableException extends RuntimeException {
    public AnalysisSandboxUnavailableException(String message) {
        super(message);
    }

    public AnalysisSandboxUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}