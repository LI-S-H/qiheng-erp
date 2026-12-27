package com.qiheng.erp.ai.business.order.purchase;

/**
 * 采购草稿确认接口响应：告诉前端确认、业务创建与 AI 恢复的真实状态。
 *
 * @param outcome 处理结果：CONFIRMED / REJECTED / FAILED_REPORTED / ALREADY_CONFIRMED /
 *                BUSINESS_CREATED_CONFIRMATION_PENDING / PROCESSING / RESULT_UNKNOWN
 * @param confirmationStatus AI 确认状态
 * @param alreadyResolved 是否命中已完成确认的重复请求
 * @param purchaseOrderId 采购单 ID
 * @param orderNo 采购单号
 * @param orderStatus 采购单状态
 * @param message 补充说明
 * @author Li
 * @since 2026-12-27
 */
public record PurchaseDraftConfirmResponse(
        String outcome,
        String confirmationStatus,
        boolean alreadyResolved,
        String purchaseOrderId,
        String orderNo,
        String orderStatus,
        String message) {
}
