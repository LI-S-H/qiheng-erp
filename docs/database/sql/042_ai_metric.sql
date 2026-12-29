-- 指标知识表：每个指标一条完整记录，MySQL 为权威来源，ES 为派生检索索引。
-- 执行前请备份数据库，并确认不存在同名表；已有库升级使用本脚本，空库初始化见 init/01-schema.sql。
CREATE TABLE `ai_metric` (
  `id` bigint NOT NULL COMMENT '指标稳定主键 ID',
  `name` varchar(128) NOT NULL COMMENT '指标标准名称',
  `aliases` json NOT NULL COMMENT '别名列表 JSON 数组',
  `keywords` json NOT NULL COMMENT '业务关键词列表 JSON 数组',
  `description` text NOT NULL COMMENT '业务定义',
  `formula` text NOT NULL COMMENT '计算公式',
  `dependencies` json NOT NULL COMMENT '计算依赖 JSON 数组，每项只含 name、tables、acquisition',
  `requirements` json NOT NULL COMMENT '计算要求与限制 JSON 字符串数组',
  `unit` varchar(32) NOT NULL DEFAULT '' COMMENT '指标单位',
  `module_code` varchar(64) NOT NULL COMMENT '所属模块编码，对应权限模块',
  `status` tinyint NOT NULL DEFAULT '1' COMMENT '状态：1启用，0停用',
  `version` int NOT NULL DEFAULT '1' COMMENT '版本号，定义/状态/权限变化时递增',
  `deleted` tinyint NOT NULL DEFAULT '0' COMMENT '逻辑删除：0正常，1删除',
  `create_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '创建时间',
  `update_time` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP ON UPDATE CURRENT_TIMESTAMP COMMENT '更新时间',
  PRIMARY KEY (`id`),
  KEY `idx_ai_metric_scope` (`module_code`,`status`,`deleted`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='AI 指标知识目录';
