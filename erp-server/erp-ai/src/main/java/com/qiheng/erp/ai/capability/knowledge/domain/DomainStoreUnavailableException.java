package com.qiheng.erp.ai.capability.knowledge.domain;

/** 领域知识 MySQL 暂时不可用，调用方应降级且不得把未核实内容当真。 */
public class DomainStoreUnavailableException extends RuntimeException {

    public DomainStoreUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
