package com.qiheng.erp.ai.capability.python;

/** 分析沙箱池没有可用位置或准备超时；本次没有执行用户代码。 */
public final class AnalysisSandboxBusyException extends RuntimeException {
    public AnalysisSandboxBusyException(String message) {
        super(message);
    }
}