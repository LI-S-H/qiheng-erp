-- 预测结果缓存：此脚本不会自动执行。执行前确认目标数据库及备份。
-- 新表仅保存可重新计算的成功结果；不要用此脚本覆盖已有同名表。
CREATE TABLE `demand_forecast_result` (
  `user_id` bigint NOT NULL COMMENT '计算结果所属用户，复用时仍须校验当前业务权限',
  `cache_key` char(64) NOT NULL COMMENT '数据口径、对象、规范化历史、算法版本与参数指纹',
  `result_json` longtext NOT NULL COMMENT '逐期预测、算法参数、回测和计算时间的 JSON',
  `created_at` datetime NOT NULL DEFAULT CURRENT_TIMESTAMP COMMENT '最近写入时间',
  PRIMARY KEY (`user_id`, `cache_key`)
) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4 COLLATE=utf8mb4_0900_ai_ci COMMENT='商品需求预测结果缓存';
-- 如需回滚，先确认表中数据不再需要并备份，获得用户明确授权后再删除此表。
