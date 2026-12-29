package com.qiheng.erp.ai.capability.knowledge.metric.domain;

import java.util.List;

/**
 * 指标计算依赖，每项只保存名称、涉及表和获取说明。
 *
 * <p>使用非 final 类而非 record：框架 Checkpoint 的 Jackson 多态序列化对列表元素类
 * 只在类型非 final 时写入类型标记，恢复后才能还原为真实依赖对象而不是普通 Map。</p>
 */
public class MetricDependency {

    private String name;
    private List<String> tables;
    private String acquisition;

    public MetricDependency() {
        this.name = "";
        this.tables = List.of();
        this.acquisition = "";
    }

    public MetricDependency(String name, List<String> tables, String acquisition) {
        this.name = name == null ? "" : name;
        this.tables = tables == null ? List.of() : List.copyOf(tables);
        this.acquisition = acquisition == null ? "" : acquisition;
    }

    public String name() {
        return name;
    }

    public List<String> tables() {
        return tables == null ? List.of() : tables;
    }

    public String acquisition() {
        return acquisition == null ? "" : acquisition;
    }

    public String getName() {
        return name();
    }

    public List<String> getTables() {
        return tables();
    }

    public String getAcquisition() {
        return acquisition();
    }

    public void setName(String name) {
        this.name = name;
    }

    public void setTables(List<String> tables) {
        this.tables = tables == null ? List.of() : List.copyOf(tables);
    }

    public void setAcquisition(String acquisition) {
        this.acquisition = acquisition;
    }
}
