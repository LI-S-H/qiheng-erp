package com.qiheng.erp.common.operation;

/**
 * 通用业务操作类型常量；业务模块与 AI 模块共用，避免各自散落字符串。
 *
 * @author Li
 * @since 2026-12-27
 */
public final class BusinessOperationTypes {

    /** AI 人工确认创建采购单草稿。 */
    public static final String PURCHASE_ORDER_CREATE = "PURCHASE_ORDER_CREATE";

    private BusinessOperationTypes() {
    }
}
