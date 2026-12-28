package com.qiheng.erp.ai.capability.knowledge.domain;

import java.util.List;

/** 单文档或批量同步结果，用于可观测日志、重试和阶段验收。 */
public record DomainSyncReport(String action, Long documentId, String sourceKey, Integer version,
                               boolean success, boolean skipped, int indexed, int patched, int deleted,
                               List<Failure> failures, String error, long elapsedMillis, List<String> oldIndices) {

    public DomainSyncReport {
        failures = failures == null ? List.of() : List.copyOf(failures);
        oldIndices = oldIndices == null ? List.of() : List.copyOf(oldIndices);
    }

    public static DomainSyncReport skipped(String action, Long documentId, String sourceKey, Integer version,
                                           long elapsedMillis) {
        return new DomainSyncReport(action, documentId, sourceKey, version, true, true, 0, 0, 0,
                List.of(), null, elapsedMillis, List.of());
    }

    public static DomainSyncReport failed(String action, Long documentId, String sourceKey, Integer version,
                                          String error, long elapsedMillis) {
        return new DomainSyncReport(action, documentId, sourceKey, version, false, false, 0, 0, 0,
                List.of(), error, elapsedMillis, List.of());
    }

    /** 单条写入/删除失败项。 */
    public record Failure(String id, String operation, String reason) {
    }
}
