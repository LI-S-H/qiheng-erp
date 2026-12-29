package com.qiheng.erp.search.rerank;

/** 重排服务不可用或响应校验失败。 */
public class RerankException extends RuntimeException {
    public RerankException(String message) {
        super(message);
    }

    public RerankException(String message, Throwable cause) {
        super(message, cause);
    }
}
