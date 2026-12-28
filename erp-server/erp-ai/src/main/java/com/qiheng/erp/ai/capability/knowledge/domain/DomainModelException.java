package com.qiheng.erp.ai.capability.knowledge.domain;

/** 领域 2B 模型调用、超时或协议解析失败。 */
public class DomainModelException extends RuntimeException {

    public DomainModelException(String message) {
        super(message);
    }

    public DomainModelException(String message, Throwable cause) {
        super(message, cause);
    }
}
