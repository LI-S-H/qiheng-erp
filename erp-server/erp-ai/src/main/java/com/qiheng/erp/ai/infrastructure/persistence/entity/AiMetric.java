package com.qiheng.erp.ai.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDependency;
import com.qiheng.erp.ai.infrastructure.persistence.handler.JsonMetricDependencyListTypeHandler;
import com.qiheng.erp.common.handler.JsonStringListTypeHandler;
import io.swagger.v3.oas.annotations.media.Schema;
import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.List;

/**
 * AI 指标知识目录；MySQL 为权威来源。
 *
 * <p>完整定义保存在本表，ES 只投影检索、权限过滤和版本判断需要的字段。</p>
 */
@Data
@Accessors(chain = true)
@TableName(value = "ai_metric", autoResultMap = true)
@Schema(name = "AiMetric", description = "AI 指标知识目录")
public class AiMetric implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @Schema(description = "指标稳定主键 ID")
    @TableId(value = "id", type = IdType.INPUT)
    private Long id;

    @Schema(description = "指标标准名称")
    @TableField("name")
    private String name;

    @Schema(description = "别名列表")
    @TableField(value = "aliases", typeHandler = JsonStringListTypeHandler.class)
    private List<String> aliases;

    @Schema(description = "业务关键词列表")
    @TableField(value = "keywords", typeHandler = JsonStringListTypeHandler.class)
    private List<String> keywords;

    @Schema(description = "业务定义")
    @TableField("description")
    private String description;

    @Schema(description = "计算公式")
    @TableField("formula")
    private String formula;

    @Schema(description = "计算依赖列表")
    @TableField(value = "dependencies", typeHandler = JsonMetricDependencyListTypeHandler.class)
    private List<MetricDependency> dependencies;

    @Schema(description = "计算要求与限制")
    @TableField(value = "requirements", typeHandler = JsonStringListTypeHandler.class)
    private List<String> requirements;

    @Schema(description = "指标单位")
    @TableField("unit")
    private String unit;

    @Schema(description = "所属模块编码")
    @TableField("module_code")
    private String moduleCode;

    @Schema(description = "状态：1 启用 / 0 停用")
    @TableField("status")
    private Integer status;

    @Schema(description = "版本号")
    @TableField("version")
    private Integer version;

    @Schema(description = "逻辑删除：0 正常 / 1 删除")
    @TableField("deleted")
    private Integer deleted;

    @Schema(description = "创建时间")
    @TableField("create_time")
    private LocalDateTime createTime;

    @Schema(description = "更新时间")
    @TableField("update_time")
    private LocalDateTime updateTime;
}
