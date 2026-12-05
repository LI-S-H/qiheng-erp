# 商品需求预测

## 算法与窗口

工作台当前提供移动平均、Holt、季节朴素、Croston、Holt-Winters、TSB 和 LightGBM 七种固定方法；一次只计算一种方法，不自动选出“最佳值”。各方法的训练窗口统一维护在 `ForecastMethod` 枚举，查询历史按 `训练窗口 + 预测天数 + 14` 计算。

LightGBM 默认使用最近 180 天，实际历史不足 180 天时使用实际长度；少于 29 天无法构造 `lag_28`，最近训练标签全为零也无法训练，两种情况都返回数据不足。特征为前 1/7/14/28 天销量、近 7/28 天均值、星期几和是否周末；按日递推预测，因此误差可能随天数累积。

回测使用三个历史起点，每个起点只用起点之前的数据重新训练；起点不足时返回回测数据不足，不影响已经得到的预测。LightGBM 固定依赖版本、参数、随机种子和单线程，并在结果中记录版本与训练窗口。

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
| `cache_key` | `char(64)` | 否 | — | 数据口径、对象、规范化历史、算法版本、训练窗口和方法缓存版本的 SHA-256 指纹 |
| `result_json` | `longtext` | 否 | — | 逐期预测、算法参数、回测和计算时间的 JSON |
| `created_at` | `datetime` | 否 | `CURRENT_TIMESTAMP` | 最近写入时间 |

索引与约束：

- ``PRIMARY KEY (`user_id`, `cache_key`)``

现有业务库先备份并确认目标后，使用 [独立建表脚本](../../../erp-server/erp-ai/src/main/resources/db/demand_forecast_result.sql)；脚本不会自动执行。回滚涉及删除结果表和其中数据，需先备份并取得明确授权。
