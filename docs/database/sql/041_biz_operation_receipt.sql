-- 已有数据库的增量结构；运行前先备份并确认不存在同名表。
-- 业务操作执行回执表：用于 AI 人工确认等需要幂等创建的场景，业务数据与回执同事务提交。
CREATE TABLE `biz_operation_receipt` (
  `id` bigint NOT NULL COMMENT '回执ID',
  `user_id` bigint NOT NULL COMMENT '操作用户ID',
  `operation_type` varchar(32) NOT NULL COMMENT '操作类型，例如 PURCHASE_ORDER_CREATE',
  `operation_key` varchar(128) CHARACTER SET utf8mb4 COLLATE utf8mb4_bin NOT NULL COMMENT '幂等键，区分大小写',
  `request_hash` char(64) NOT NULL COMMENT '业务参数归一化后的 SHA-256 指纹',
  `business_id` varchar(64) DEFAULT NULL COMMENT '业务主键，例如采购单ID',
  `business_no` varchar(64) DEFAULT NULL COMMENT '业务单号，例如采购单号',
  `execution_result` json DEFAULT NULL COMMENT '实际执行结果快照，包含业务参数',
  `create_time` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) COMMENT '创建时间',
  `update_time` datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6) ON UPDATE CURRENT_TIMESTAMP(6) COMMENT '更新时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_biz_operation_receipt` (`user_id`,`operation_type`,`operation_key`),
  KEY `idx_biz_operation_receipt_business` (`operation_type`,`business_id`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='业务操作执行回执';
