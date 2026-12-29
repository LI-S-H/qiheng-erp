package com.qiheng.erp.ai.capability.knowledge.metric;

import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiMetric;

import java.util.List;

/** MySQL 行记录与领域对象、ES 投影之间的转换。 */
public final class AiMetricConverter {

    private AiMetricConverter() {
    }

    public static MetricDefinition definition(AiMetric row) {
        return new MetricDefinition(row.getId(), row.getName(), row.getDescription(), row.getFormula(),
                row.getDependencies() == null ? List.of() : row.getDependencies(),
                row.getRequirements() == null ? List.of() : row.getRequirements(),
                row.getUnit(), row.getModuleCode(),
                row.getStatus() == null ? 0 : row.getStatus(),
                row.getVersion() == null ? 0 : row.getVersion());
    }

    public static MetricDocument document(AiMetric row) {
        return new MetricDocument(row.getId(), row.getName(),
                row.getAliases() == null ? List.of() : row.getAliases(),
                row.getKeywords() == null ? List.of() : row.getKeywords(),
                row.getDescription(), row.getModuleCode(),
                row.getStatus() == null ? 0 : row.getStatus(),
                row.getVersion() == null ? 1 : row.getVersion());
    }

    /** 指标是否已逻辑删除。 */
    public static boolean isDeleted(AiMetric row) {
        return row != null && Integer.valueOf(1).equals(row.getDeleted());
    }

    /** 指标是否启用；仅 status=1 可参与检索和注入。 */
    public static boolean isEnabled(AiMetric row) {
        return row != null && Integer.valueOf(1).equals(row.getStatus());
    }
}
