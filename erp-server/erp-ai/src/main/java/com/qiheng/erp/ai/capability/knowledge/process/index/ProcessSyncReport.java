package com.qiheng.erp.ai.capability.knowledge.process.index;

import java.util.List;

/** 流程知识单文档同步/索引运维结果。 */
public record ProcessSyncReport(String operation, Long id, String processCode, String operationCode,
                                Integer version, boolean success, boolean skipped, int indexed, int deleted,
                                List<String> issues, String error, long elapsedMillis, List<String> indices) {

    public ProcessSyncReport {
        issues = issues == null ? List.of() : List.copyOf(issues);
        indices = indices == null ? List.of() : List.copyOf(indices);
        error = error == null ? null : error;
    }

    public static ProcessSyncReport skipped(String operation, Long id, String processCode, String operationCode,
                                            Integer version, long elapsedMillis) {
        return new ProcessSyncReport(operation, id, processCode, operationCode, version, true, true, 0, 0,
                List.of(), null, elapsedMillis, List.of());
    }

    public static ProcessSyncReport failed(String operation, Long id, String processCode, String operationCode,
                                           Integer version, String error, long elapsedMillis) {
        return new ProcessSyncReport(operation, id, processCode, operationCode, version, false, false, 0, 0,
                List.of(), error, elapsedMillis, List.of());
    }
}
