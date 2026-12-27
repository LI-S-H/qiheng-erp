package com.qiheng.erp.ai.business.order.purchase;

import com.qiheng.erp.common.operation.BusinessOperationTypes;

/**
 * 采购单人工确认操作键：由后端按会话和待确认工具调用编号生成，前端不参与拼接。
 *
 * @author Li
 * @since 2026-12-27
 */
public final class PurchaseConfirmationKeys {

    private PurchaseConfirmationKeys() {
    }

    /**
     * 生成采购创建操作的幂等键。
     *
     * @param conversationId 会话编号
     * @param toolCallId 已校验的待确认工具调用编号
     * @return 幂等键
     */
    public static String createOperationKey(long conversationId, String toolCallId) {
        return BusinessOperationTypes.PURCHASE_ORDER_CREATE + ":" + conversationId + ":" + toolCallId;
    }
}
