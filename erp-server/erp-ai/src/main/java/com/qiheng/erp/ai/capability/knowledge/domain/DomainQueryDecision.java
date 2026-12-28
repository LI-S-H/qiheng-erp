package com.qiheng.erp.ai.capability.knowledge.domain;

/**
 * 领域判断及改写结果。
 *
 * @param needRetrieval 是否需要检索；协议异常和强制搜索误判 false 时降级为 true 使用原句检索
 * @param rewrittenQuery 改写查询；无需检索时 null
 * @param degraded      是否发生协议/超时/预算降级
 * @param error         降级原因
 * @param elapsedMillis 调用耗时
 * @param model         实际模型名
 */
public record DomainQueryDecision(boolean needRetrieval, String rewrittenQuery, boolean degraded, String error,
                                  long elapsedMillis, String model) {

    public static DomainQueryDecision noRetrieval(String model, long elapsed) {
        return new DomainQueryDecision(false, null, false, null, elapsed, model);
    }

    public static DomainQueryDecision retrieve(String rewrittenQuery, boolean degraded, String error, String model,
                                               long elapsed) {
        return new DomainQueryDecision(true, rewrittenQuery, degraded, error, elapsed, model);
    }
}
