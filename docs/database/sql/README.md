# 数据库增量脚本与历史结构

## 增量脚本

| 文件 | 用途 |
|---|---|
| `039_ai_experience_task.sql` | 增加 AI 经验提取任务状态表；不回填历史任务，不修改已有经验。 |
| `040_drop_ai_experience_deleted.sql` | 删除 `ai_agent_experience.deleted` 逻辑删除列并重建索引。执行前先备份并清理 `deleted = 1` 的历史数据；脚本不可重复执行。 |
| `041_biz_operation_receipt.sql` | 新增通用业务操作执行回执表 `biz_operation_receipt`，用于 AI 人工确认创建采购单等幂等场景；业务数据与回执同事务提交。执行前先备份并确认不存在同名表。 |
| `2026-11-22-product-reference-price-to-cents.sql` | 商品参考价从元改为分，与交易金额统一口径。 |

## 历史结构导出

`erp-schema-2026-11-21.sql`、`erp-schema-2026-11-22.sql` 和 `erp-system-data-2026-11-21.sql` 是当时的结构与系统数据快照，保留原始内容用于对照，**不代表当前结构**。当前空库结构以 [init/01-schema.sql](../init/01-schema.sql) 为准；已有库升级按上面的增量脚本和 [初始化说明](../init/README.md)处理。