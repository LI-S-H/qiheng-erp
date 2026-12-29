package com.qiheng.erp.ai.capability.knowledge.metric.domain;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.List;

/**
 * 会话指标知识完整定义；保存在 State 的 metricContext 中，不包含检索别名和关键词。
 *
 * @param id           稳定指标 ID
 * @param name         标准名称
 * @param description  业务定义
 * @param formula      权威计算公式
 * @param dependencies 计算依赖
 * @param requirements 计算要求与限制
 * @param unit         单位
 * @param moduleCode   所属模块编码
 * @param status       状态：1 启用 / 0 停用
 * @param version      版本号
 */
public record MetricDefinition(long id, String name, String description, String formula,
                               List<MetricDependency> dependencies, List<String> requirements,
                               String unit, String moduleCode, int status, int version) {

    public MetricDefinition {
        dependencies = dependencies == null ? List.of() : List.copyOf(dependencies);
        requirements = requirements == null ? List.of() : List.copyOf(requirements);
        name = name == null ? "" : name;
        description = description == null ? "" : description;
        formula = formula == null ? "" : formula;
        unit = unit == null ? "" : unit;
        moduleCode = moduleCode == null ? "" : moduleCode;
    }

    /** 是否处于可注入的启用状态。 */
    @JsonIgnore
    public boolean isEnabled() {
        return status == 1;
    }
}
