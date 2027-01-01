package com.qiheng.erp.search.rerank;

import java.time.Duration;

/**
 * 专用重排服务端口；业务侧不解析模型响应，只消费校验后的 ID→分数结果。
 */
public interface RerankService {
    /**
     * 对候选逐项评分，排队和推理共用剩余时间。
     *
     * @param request 问题和候选
     * @param timeout 本次评分剩余时间
     * @return 校验并映射后的分数
     */
    RerankResult rerank(RerankRequest request, Duration timeout);
}
