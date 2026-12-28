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

/** 领域知识父块、子块与独立块实体。 */
@Data
@Accessors(chain = true)
@TableName("ai_domain_chunk")
public class AiDomainChunk implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.AUTO)
    private Long id;
    @TableField("document_id")
    private Long documentId;
    @TableField("parent_id")
    private Long parentId;
    @TableField("title")
    private String title;
    @TableField("section_path")
    private String sectionPath;
    @TableField("content")
    private String content;
    @TableField("content_hash")
    private String contentHash;
    @TableField("token_count")
    private Integer tokenCount;
    @TableField("searchable")
    private Integer searchable;
    @TableField("sort_order")
    private Integer sortOrder;
    @TableField("created_at")
    private LocalDateTime createdAt;
    @TableField("updated_at")
    private LocalDateTime updatedAt;
}
