package com.qiheng.erp.ai.capability.knowledge.domain;

import java.util.List;

/** 只读对账结果：区分 MySQL 目标与 ES 实际，记录不一致项，不执行修复。 */
public record DomainReconcileReport(Long documentId, String sourceKey, Integer version, String syncStatus,
                                    boolean clean, int expectedCount, int actualCount,
                                    List<Long> missingIds, List<Long> extraIds, List<Issue> issues) {

    public DomainReconcileReport {
        missingIds = missingIds == null ? List.of() : List.copyOf(missingIds);
        extraIds = extraIds == null ? List.of() : List.copyOf(extraIds);
        issues = issues == null ? List.of() : List.copyOf(issues);
    }

    /** 对账不一致项；字段为 MySQL 与 ES 的语义字段名。 */
    public record Issue(Long chunkId, String field, String message) {
    }
}
