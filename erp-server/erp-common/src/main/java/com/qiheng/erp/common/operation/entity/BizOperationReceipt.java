package com.qiheng.erp.common.operation.entity;

import com.baomidou.mybatisplus.annotation.IdType;
import com.baomidou.mybatisplus.annotation.TableField;
import com.baomidou.mybatisplus.annotation.TableId;
import com.baomidou.mybatisplus.annotation.TableName;
import lombok.Data;
import lombok.experimental.Accessors;

import java.io.Serial;
import java.io.Serializable;
import java.time.LocalDateTime;

/**
 * 业务操作执行回执：同一用户、操作类型、幂等键只能成功执行一次。
 *
 * <p>回执只保留成功记录；业务失败随业务事务整体回滚，不落失败记录。</p>
 *
 * @author Li
 * @since 2026-12-27
 */
@Data
@Accessors(chain = true)
@TableName("biz_operation_receipt")
public class BizOperationReceipt implements Serializable {

    @Serial
    private static final long serialVersionUID = 1L;

    @TableId(value = "id", type = IdType.ASSIGN_ID)
    private Long id;

    @TableField("user_id")
    private Long userId;

    @TableField("operation_type")
    private String operationType;

    @TableField("operation_key")
    private String operationKey;

    @TableField("request_hash")
    private String requestHash;

    @TableField("business_id")
    private String businessId;

    @TableField("business_no")
    private String businessNo;

    /** 执行结果快照的 JSON 文本；占位阶段允许为空。 */
    @TableField("execution_result")
    private String executionResult;

    @TableField("create_time")
    private LocalDateTime createTime;

    @TableField("update_time")
    private LocalDateTime updateTime;
}
