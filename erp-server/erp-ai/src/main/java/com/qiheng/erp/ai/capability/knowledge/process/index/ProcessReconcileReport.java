package com.qiheng.erp.ai.capability.knowledge.process.index;

import java.util.List;

/** 流程知识 MySQL 与 ES 投影只读对账结果。 */
public record ProcessReconcileReport(Long id, Integer version, String syncStatus, boolean clean,
                                     List<String> missing, List<String> extra, List<String> issues) {

    public ProcessReconcileReport {
        missing = missing == null ? List.of() : List.copyOf(missing);
        extra = extra == null ? List.of() : List.copyOf(extra);
        issues = issues == null ? List.of() : List.copyOf(issues);
    }
}
