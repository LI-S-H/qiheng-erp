package com.qiheng.erp.ai.business.order.purchase;

import java.util.List;
import java.util.Map;

/**
 * 采购草稿确认请求：前端只提交用户决定和最终参数，业务执行与幂等由后端完成。
 *
 * @param decision 用户决定：APPROVE 创建，REJECT 驳回
 * @param userNote 用户修改说明，可空
 * @param params 用户确认后的采购参数；APPROVE 首次确认必填，已有执行回执继续确认时可省略
 * @param reasons 驳回原因；REJECT 使用
 * @param suggestion 驳回补充要求；REJECT 使用
 * @author Li
 * @since 2026-12-27
 */
public record PurchaseDraftConfirmRequest(
        String decision,
        String userNote,
        Map<String, Object> params,
        List<String> reasons,
        String suggestion) {

    /** 同意创建。 */
    public static final String DECISION_APPROVE = "APPROVE";
    /** 驳回草稿。 */
    public static final String DECISION_REJECT = "REJECT";
}
