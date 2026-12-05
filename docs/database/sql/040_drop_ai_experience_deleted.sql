-- 删除 ai_agent_experience 的逻辑删除列。
-- 背景：经验合并已改为“事务内物理删除旧集 + 批量插入新集”，不再写入 deleted=1。
-- 执行前先确认 deleted=1 的历史数据已按需清理并备份；本脚本只改结构，不删数据行。
-- 适用：已按 01-schema.sql 或旧版建表创建、且仍包含 deleted 列的环境。
-- 不可重复执行：列已删除后再次执行会报错。
-- 使用单条 ALTER，依赖 MySQL 8 原子 DDL；任一步失败时不会留下半成品结构。

ALTER TABLE `ai_agent_experience`
  DROP INDEX `idx_agent_experience_query`,
  DROP INDEX `idx_agent_experience_list`,
  DROP COLUMN `deleted`,
  ADD KEY `idx_agent_experience_query` (`agent_type`, `status`, `effective_from`),
  ADD KEY `idx_agent_experience_list` (`agent_type`, `status`, `id`);