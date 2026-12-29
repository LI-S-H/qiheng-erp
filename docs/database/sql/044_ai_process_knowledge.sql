-- 操作流程知识文档表：一行一份完整 PROCESS / OPERATION 文档，MySQL 为权威来源，ES 仅做检索投影。
-- 已有库升级使用本脚本；执行前请备份数据库并确认不存在同名表。空库初始化见 init/01-schema.sql。
CREATE TABLE `ai_process_knowledge` (
  `id` bigint NOT NULL AUTO_INCREMENT COMMENT '知识唯一标识',
  `knowledge_type` varchar(32) NOT NULL COMMENT '知识分类：PROCESS 流程 / OPERATION 操作规则',
  `process_code` varchar(64) NOT NULL COMMENT '流程内部编码',
  `operation_code` varchar(64) NOT NULL DEFAULT '' COMMENT '操作内部编码，PROCESS 文档为空串',
  `name` varchar(128) NOT NULL COMMENT '知识名称',
  `aliases` json NOT NULL COMMENT '检索别名 JSON 字符串数组',
  `description` text NOT NULL COMMENT '检索描述及唯一向量化内容',
  `content` mediumtext NOT NULL COMMENT '完整 Markdown 正文（含状态机）',
  `version` int NOT NULL DEFAULT '1' COMMENT '知识版本，内容/状态变化时递增',
  `status` tinyint NOT NULL DEFAULT '1' COMMENT '状态：1 启用 / 0 停用',
  `sync_status` varchar(32) NOT NULL DEFAULT 'PENDING' COMMENT 'ES 同步状态：PENDING/SUCCESS/FAILED',
  `sync_error` varchar(1000) DEFAULT NULL COMMENT '同步失败摘要',
  `create_time` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) COMMENT '创建时间',
  `update_time` datetime(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3) COMMENT '更新时间',
  PRIMARY KEY (`id`),
  UNIQUE KEY `uk_process_business` (`process_code`,`operation_code`),
  KEY `idx_process_sync` (`sync_status`,`update_time`),
  KEY `idx_process_status` (`status`,`knowledge_type`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='AI 操作流程知识文档';
