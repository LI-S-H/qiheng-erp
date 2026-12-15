package com.qiheng.erp.ai.capability.dataset;

/** 数据集引用的当前授权检查。 */
public interface DatasetAccess {
    void verify(DatasetRecord record);
}
