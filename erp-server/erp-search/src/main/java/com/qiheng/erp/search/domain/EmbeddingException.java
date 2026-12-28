package com.qiheng.erp.search.domain;

/** 向量编码不可用或返回非法结果。 */
public class EmbeddingException extends RuntimeException {

    public EmbeddingException(String message) {
        super(message);
    }

    public EmbeddingException(String message, Throwable cause) {
        super(message, cause);
    }
}
