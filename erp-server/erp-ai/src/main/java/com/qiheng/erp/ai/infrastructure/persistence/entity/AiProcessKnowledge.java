package com.qiheng.erp.ai.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import com.qiheng.erp.common.handler.JsonStringListTypeHandler;
import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;
import java.util.List;

/**
 * 操作流程知识文档表实体：MySQL 为唯一权威来源，一行对应一个 PROCESS 或 OPERATION 完整文档。
 */
@Data
@Accessors(chain = true)
@TableName(value = "ai_process_knowledge", autoResultMap = true)
public class AiProcessKnowledge implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;
    @TableField("knowledge_type")
    private String knowledgeType;
    @TableField("process_code")
    private String processCode;
    @TableField("operation_code")
    private String operationCode;
    @TableField("name")
    private String name;
    @TableField(value = "aliases", typeHandler = JsonStringListTypeHandler.class)
    private List<String> aliases;
    @TableField("description")
    private String description;
    @TableField("content")
    private String content;
    @TableField("version")
    private Integer version;
    @TableField("status")
    private Integer status;
    @TableField("sync_status")
    private String syncStatus;
    @TableField("sync_error")
    private String syncError;
    @TableField("create_time")
    private LocalDateTime createTime;
    @TableField("update_time")
    private LocalDateTime updateTime;
}
