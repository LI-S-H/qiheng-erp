package com.qiheng.erp.purchase.service.support;

import com.qiheng.erp.common.util.HashUtil;
import com.qiheng.erp.purchase.domain.purchaseorder.dto.PurchaseOrderCreateDto;
import com.qiheng.erp.purchase.domain.purchaseorder.dto.PurchaseOrderItemDto;

import java.math.BigDecimal;

/**
 * 采购创建请求的业务参数指纹：业务模块与 AI 确认模块共用同一归一化规则。
 *
 * <p>只包含影响采购单内容的字段；不包含幂等键、明细主键和客户端提示精度。
 * 数字按 BigDecimal 去尾零，字符串去空格，空备注与 null 统一为空串。</p>
 *
 * @author Li
 * @since 2026-12-27
 */
public final class PurchaseOrderRequestFingerprint {

    private PurchaseOrderRequestFingerprint() {
    }

    /**
     * 计算采购创建请求指纹。
     *
     * @param dto 采购创建参数
     * @return 64 位 SHA-256 十六进制串
     */
    public static String sha256(PurchaseOrderCreateDto dto) {
        StringBuilder content = new StringBuilder();
        content.append("supplierId=").append(text(dto.getSupplierId())).append('\u001e');
        content.append("warehouseId=").append(text(dto.getWarehouseId())).append('\u001e');
        content.append("expectedArrivalDate=")
                .append(dto.getExpectedArrivalDate() == null ? "" : dto.getExpectedArrivalDate().toString())
                .append('\u001e');
        content.append("remark=").append(text(dto.getRemark())).append('\u001e');
        content.append("items=");
        if (dto.getItems() != null) {
            for (PurchaseOrderItemDto item : dto.getItems()) {
                content.append('[')
                        .append("supplierProductId=").append(text(item.getSupplierProductId())).append('\u001f')
                        .append("productId=").append(text(item.getProductId())).append('\u001f')
                        .append("quantity=").append(decimal(item.getQuantity())).append('\u001f')
                        .append("unitPrice=").append(decimal(item.getUnitPrice())).append('\u001f')
                        .append("remark=").append(text(item.getRemark()))
                        .append(']');
            }
        }
        return HashUtil.sha256Hex(content.toString());
    }

    /** 文本归一化：去空格，空白归为空串。 */
    private static String text(String value) {
        return value == null ? "" : value.trim();
    }

    /** 数字归一化：12.50 与 12.5 生成同一文本。 */
    private static String decimal(BigDecimal value) {
        if (value == null) {
            return "";
        }
        BigDecimal normalized = value.stripTrailingZeros();
        return normalized.scale() < 0 ? normalized.setScale(0).toPlainString() : normalized.toPlainString();
    }
}
