package com.qiheng.erp.ai.infrastructure.persistence.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;

/** 领域知识文档表实体，MySQL 为唯一权威来源。 */
@Data
@Accessors(chain = true)
@TableName("ai_domain_document")
public class AiDomainDocument implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;
    @TableField("source_key")
    private String sourceKey;
    @TableField("title")
    private String title;
    @TableField("domain")
    private String domain;
    @TableField("content")
    private String content;
    @TableField("content_hash")
    private String contentHash;
    @TableField("version")
    private Integer version;
    @TableField("sync_status")
    private String syncStatus;
    @TableField("sync_error")
    private String syncError;
    @TableField("embedding_model")
    private String embeddingModel;
    @TableField("chunk_policy")
    private String chunkPolicy;
    @TableField("status")
    private Integer status;
    @TableField("deleted")
    private Integer deleted;
    @TableField("created_at")
    private LocalDateTime createdAt;
    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
