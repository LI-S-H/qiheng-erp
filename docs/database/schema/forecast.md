# 商品需求预测

## `demand_forecast_task`

用途：按单个商品、仓库范围和算法登记预测轮次，保存状态、预测与回测结果；不用于创建采购单或修改库存。

| 字段 | 类型 | 允许 NULL | 默认值 | 字段说明 |
|---|---|---|---|---|
| `id` | `bigint` | 否 | — | 雪花任务 ID |
| `fingerprint` | `char(64)` | 否 | — | 算法实际输入的 SHA-256 指纹，不包含用户 |
| `product_id` | `bigint` | 否 | — | 商品 ID |
| `warehouse_scope` | `varchar(16)` | 否 | — | ALL 或 SPECIFIC |
| `warehouse_id` | `bigint` | 是 | `NULL` | SPECIFIC 对应的仓库 ID |
| `method` | `varchar(32)` | 否 | — | 英文算法编码 |
| `forecast_periods` | `int` | 否 | — | 未来预测天数 |
| `status` | `varchar(32)` | 否 | — | 排队、执行、成功、数据不足、失败或超时 |
| `is_active` | `tinyint` | 生成列 | — | 由任务状态生成，活动为 1，否则为 0 |
| `result_json` | `longtext` | 是 | `NULL` | 预测、回测或错误结果 |
| `deadline` | `datetime(3)` | 否 | — | 包含排队时间的任务截止时间 |
| `created_at` | `datetime(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 创建时间 |
| `started_at` | `datetime(3)` | 是 | `NULL` | 开始执行时间 |
| `completed_at` | `datetime(3)` | 是 | `NULL` | 终态时间 |

索引与约束：

- PRIMARY KEY (`id`)
- UNIQUE KEY `uk_forecast_active` (`fingerprint`, (CASE WHEN `status` IN ('PENDING', 'RUNNING') THEN 1 ELSE NULL END))
- KEY `idx_forecast_fingerprint` (`fingerprint`,`status`,`completed_at`,`id`)

`uk_forecast_active` 对活动状态生成唯一索引键，同一指纹最多一条活动任务；终态不限制历史条数。

现有开发库使用 [独立建表脚本](../../../erp-server/erp-ai/src/main/resources/db/demand_forecast_task.sql)，不得覆盖同名表；回滚删除表会删除任务和结果，须先备份并取得授权。

## `demand_forecast_result`

用途：按用户和输入指纹复用商品销售出库需求的成功预测结果；结果不是采购单或库存事实。相同数据和算法条件才能复用，读取时仍需检查用户当前业务权限。缓存不提供历史预测回看，本版没有自动过期清理。

| 字段 | 类型 | 允许 NULL | 默认值 | 字段说明 |
|---|---|---|---|---|
| `user_id` | `bigint` | 否 | — | 所属用户 ID，按用户隔离缓存 |
| `cache_key` | `char(64)` | 否 | — | 数据口径、对象、规范化历史、算法版本与参数的 SHA-256 指纹 |
| `result_json` | `longtext` | 否 | — | 逐期预测、算法参数、回测和计算时间的 JSON |
| `created_at` | `datetime` | 否 | `CURRENT_TIMESTAMP` | 最近写入时间 |

索引与约束：

- ``PRIMARY KEY (`user_id`, `cache_key`)``

现有业务库先备份并确认目标后，使用 [独立建表脚本](../../../erp-server/erp-ai/src/main/resources/db/demand_forecast_result.sql)；脚本不会自动执行。回滚涉及删除结果表和其中数据，需先备份并取得明确授权。
