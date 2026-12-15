package com.qiheng.erp.ai.shared.agent;

/**
 * 确认已失效：检查点不再停在待确认调用，或调用编号不匹配。
 *
 * @author Li
 * @since 2026-12-15
 */
public class ConfirmationExpiredException extends IllegalStateException {
    /**
     * 使用统一提示构造异常。
     */
    public ConfirmationExpiredException() {
        super("确认已失效，请重新发起");
    }
}
