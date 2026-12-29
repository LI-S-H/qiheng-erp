# 数据库增量脚本与历史结构

## 增量脚本

| 文件 | 用途 |
|---|---|
| `039_ai_experience_task.sql` | 增加 AI 经验提取任务状态表；不回填历史任务，不修改已有经验。 |
| `040_drop_ai_experience_deleted.sql` | 删除 `ai_agent_experience.deleted` 逻辑删除列并重建索引。执行前先备份并清理 `deleted = 1` 的历史数据；脚本不可重复执行。 |
| `041_biz_operation_receipt.sql` | 新增通用业务操作执行回执表 `biz_operation_receipt`，用于 AI 人工确认创建采购单等幂等场景；业务数据与回执同事务提交。执行前先备份并确认不存在同名表。 |
| `042_ai_metric.sql` | 新增 AI 指标知识目录表 `ai_metric`；指标定义、状态和权限变化均递增 `version`，定义与依赖直接存于本表。执行前先备份并确认不存在同名表。 |
| `043_ai_metric_seed.sql` | 写入 `ai_metric` 初始指标目录（55 条，1001 待确认 `status=0`，其余启用）；使用 `INSERT IGNORE`，可重复执行且不覆盖已有维护数据。空库初始化使用 [init/04-ai-metric-seed.sql](../init/04-ai-metric-seed.sql)。 |
| `2026-11-22-product-reference-price-to-cents.sql` | 商品参考价从元改为分，与交易金额统一口径。 |

## 历史结构导出

`erp-schema-2026-11-21.sql`、`erp-schema-2026-11-22.sql` 和 `erp-system-data-2026-11-21.sql` 是当时的结构与系统数据快照，保留原始内容用于对照，**不代表当前结构**。当前空库结构以 [init/01-schema.sql](../init/01-schema.sql) 为准；已有库升级按上面的增量脚本和 [初始化说明](../init/README.md)处理。
| `044_ai_process_knowledge.sql` | 新增操作流程知识文档表 `ai_process_knowledge`：一行一份完整 PROCESS/OPERATION 文档，`(process_code, operation_code)` 唯一，内容或状态变化递增 version 并标记 PENDING；不切块、不存向量。已有库执行前备份并确认不存在同名表。 |
