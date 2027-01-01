package com.qiheng.erp.ai.capability.knowledge.process;

/** 流程本地模型协议或调用异常。 */
public class ProcessModelException extends RuntimeException {

    public ProcessModelException(String message) {
        super(message);
    }

    public ProcessModelException(String message, Throwable cause) {
        super(message, cause);
    }
}
