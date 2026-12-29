package com.qiheng.erp.search.rerank;

import java.time.Duration;

/**
 * 专用重排服务端口；业务侧不解析模型响应，只消费校验后的 ID→分数结果。
 */
public interface RerankService {
    /**
     * 对候选逐项评分。
     *
     * @param request 问题和候选
     * @return 校验并映射后的分数
     */
    RerankResult rerank(RerankRequest request);

    /** 是否支持跨模块剩余超时；旧实现默认不支持，保持原有调用行为。 */
    default boolean supportsDeadline() {
        return false;
    }

    /** 兼容带剩余时间的重载；默认委托给原入口。 */
    default RerankResult rerank(RerankRequest request, Duration timeout) {
        return rerank(request);
    }
}
