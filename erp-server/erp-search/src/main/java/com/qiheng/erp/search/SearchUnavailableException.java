package com.qiheng.erp.search;

/** Elasticsearch 连接、超时或服务端不可用；与正常零命中区分。 */
public class SearchUnavailableException extends SearchException {
    public SearchUnavailableException(String message) {
        super(message);
    }

    public SearchUnavailableException(String message, Throwable cause) {
        super(message, cause);
    }
}
