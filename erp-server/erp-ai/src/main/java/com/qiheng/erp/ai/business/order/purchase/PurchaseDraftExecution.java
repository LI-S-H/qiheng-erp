package com.qiheng.erp.ai.business.order.purchase;

import java.time.LocalDateTime;
import java.util.Map;

/**
 * 采购草稿执行结果查询：业务是否创建成功与 AI 确认状态分开返回。
 *
 * @param executed 采购单是否已经创建成功
 * @param confirmationStatus AI 确认状态：PENDING / RESOLVED / REJECTED / FAILED / CANCELLED / EXPIRED / UNKNOWN
 * @param purchaseOrderId 采购单 ID
 * @param orderNo 采购单号
 * @param orderStatus 采购单状态
 * @param executeTime 业务执行时间
 * @param finalParams 实际创建的业务参数快照；未执行或快照缺失时为空
 * @author Li
 * @since 2026-12-27
 */
public record PurchaseDraftExecution(
        boolean executed,
        String confirmationStatus,
        String purchaseOrderId,
        String orderNo,
        String orderStatus,
        LocalDateTime executeTime,
        Map<String, Object> finalParams) {
}
