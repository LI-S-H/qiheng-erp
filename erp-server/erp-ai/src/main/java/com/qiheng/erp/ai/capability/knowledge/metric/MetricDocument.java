package com.qiheng.erp.ai.capability.knowledge.metric;

import java.util.List;

/**
 * ES 索引投影，只保存检索、权限过滤和版本判断需要的字段。
 *
 * @param id          指标 ID
 * @param name        标准名称
 * @param aliases     别名
 * @param keywords    业务关键词
 * @param description 业务定义
 * @param moduleCode  所属模块
 * @param status      状态
 * @param version     版本
 */
public record MetricDocument(long id, String name, List<String> aliases, List<String> keywords,
                             String description, String moduleCode, int status, int version) {

    public MetricDocument {
        aliases = aliases == null ? List.of() : List.copyOf(aliases);
        keywords = keywords == null ? List.of() : List.copyOf(keywords);
        name = name == null ? "" : name;
        description = description == null ? "" : description;
        moduleCode = moduleCode == null ? "" : moduleCode;
    }
}
