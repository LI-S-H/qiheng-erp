-- 仅供新环境初始化和实现方对照。已有表先比对结构，禁止清空、重建或覆盖首批知识。
CREATE TABLE IF NOT EXISTS ai_domain_document (
  id BIGINT NOT NULL AUTO_INCREMENT,
  source_key VARCHAR(160) NOT NULL COMMENT '稳定的导入标识，首批为相对文件名，不随标题改变',
  title VARCHAR(255) NOT NULL,
  domain VARCHAR(48) NOT NULL COMMENT '业务分类，仅用于管理与分析',
  content LONGTEXT NOT NULL COMMENT '完整 Markdown 原文',
  content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  version INT NOT NULL DEFAULT 1,
  sync_status VARCHAR(16) NOT NULL DEFAULT 'PENDING' COMMENT 'PENDING SUCCESS FAILED',
  sync_error VARCHAR(1000) DEFAULT NULL,
  embedding_model VARCHAR(120) NOT NULL COMMENT '该版本目标向量模型',
  chunk_policy VARCHAR(48) NOT NULL COMMENT '切片策略版本',
  status TINYINT NOT NULL DEFAULT 1 COMMENT '1 启用 0 停用',
  deleted TINYINT NOT NULL DEFAULT 0,
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  UNIQUE KEY uk_domain_source (source_key),
  KEY idx_domain_sync (sync_status,updated_at)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='可共享的 ERP 领域知识文档';
CREATE TABLE IF NOT EXISTS ai_domain_chunk (
  id BIGINT NOT NULL AUTO_INCREMENT,
  document_id BIGINT NOT NULL,
  parent_id BIGINT DEFAULT NULL,
  title VARCHAR(255) NOT NULL,
  section_path VARCHAR(1500) NOT NULL COMMENT '含文档和当前标题，分隔符为 空格>空格',
  content MEDIUMTEXT NOT NULL,
  content_hash CHAR(64) CHARACTER SET ascii COLLATE ascii_bin NOT NULL,
  token_count INT NOT NULL,
  searchable TINYINT NOT NULL,
  sort_order INT NOT NULL COMMENT '同文档中从1开始的先序编号',
  created_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3),
  updated_at DATETIME(3) NOT NULL DEFAULT CURRENT_TIMESTAMP(3) ON UPDATE CURRENT_TIMESTAMP(3),
  PRIMARY KEY (id),
  KEY idx_document_hash (document_id,content_hash),
  KEY idx_parent_id (parent_id),
  KEY idx_document_order (document_id,sort_order)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COMMENT='领域知识父块、子块与独立块';
