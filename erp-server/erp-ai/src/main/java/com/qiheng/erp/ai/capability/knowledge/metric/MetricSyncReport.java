package com.qiheng.erp.ai.capability.knowledge.metric;

import java.util.List;

/**
 * 指标索引同步报告：记录数量、失败项和耗时，用于追踪与重试。
 *
 * @param action          操作类型
 * @param alias           对外别名
 * @param physicalIndex   本次目标物理索引
 * @param total           目标数量
 * @param succeeded       成功数量
 * @param deleted         删除数量
 * @param failures        失败项
 * @param error           整体错误；成功时为空
 * @param tookMillis      耗时
 * @param previousIndices 切换前别名指向的旧索引
 */
public record MetricSyncReport(String action, String alias, String physicalIndex, int total, int succeeded,
                               int deleted, List<Failure> failures, String error, long tookMillis,
                               List<String> previousIndices) {

    public MetricSyncReport {
        failures = failures == null ? List.of() : List.copyOf(failures);
        previousIndices = previousIndices == null ? List.of() : List.copyOf(previousIndices);
    }

    public boolean success() {
        return error == null && failures.isEmpty();
    }

    /** 单指标失败项。 */
    public record Failure(Long id, String idText, String operation, String reason) {
    }
}
