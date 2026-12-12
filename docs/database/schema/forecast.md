# 商品需求预测

## 算法与窗口

工作台当前提供移动平均、Holt、季节朴素、Croston、Holt-Winters、TSB 和 LightGBM 七种固定方法；界面一次选择一种方法，统一结果接口按“对象 + 方法”逐项登记任务，不自动选出“最佳值”。历史数据按“商品 + 仓库范围 + 仓库 ID”分组查询，同组不同算法共享一次取数并按各自窗口截取。各方法的训练窗口统一维护在 `ForecastMethod` 枚举，查询历史按 `训练窗口 + 预测天数 + 14` 计算。分析智能体通过 `forecastDemand` 复用同一预测服务，不另写算法，也不新增预测结果表。

LightGBM 默认使用最近 180 天，实际历史不足 180 天时使用实际长度；少于 29 天无法构造 `lag_28`，最近训练标签全为零也无法训练，两种情况都返回数据不足。特征为前 1/7/14/28 天销量、近 7/28 天均值、星期几和是否周末；按日递推预测，因此误差可能随天数累积。

回测使用三个历史起点，每个起点只用起点之前的数据重新训练；起点不足时返回回测数据不足，不影响已经得到的预测。LightGBM 固定依赖版本、参数、随机种子和单线程，并在结果中记录版本与训练窗口。回测还按预测步长返回残差标准差 `residualStd`，用于生成 95% 近似参考区间；区间不可用时为空。Java 侧结果物化版本参与缓存指纹，调整区间系数、舍入或点结构时必须升级。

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
| `full_result_json` | `longtext` | 是 | `NULL` | 历史遗留字段，服务不再读写；旧库可保留原列 |
| `deadline` | `datetime(3)` | 否 | — | 包含排队时间的任务截止时间 |
| `created_at` | `datetime(3)` | 否 | `CURRENT_TIMESTAMP(3)` | 创建时间 |
| `started_at` | `datetime(3)` | 是 | `NULL` | 开始执行时间 |
| `completed_at` | `datetime(3)` | 是 | `NULL` | 终态时间 |

索引与约束：

- PRIMARY KEY (`id`)
- UNIQUE KEY `uk_forecast_active` (`fingerprint`, (CASE WHEN `status` IN ('PENDING', 'RUNNING') THEN 1 ELSE NULL END))
- KEY `idx_forecast_fingerprint` (`fingerprint`,`status`,`completed_at`,`id`)

`uk_forecast_active` 对活动状态生成唯一索引键，同一指纹最多一条活动任务；终态不限制历史条数。

现有开发库使用 [独立建表脚本](../../../erp-server/erp-ai/src/main/resources/db/demand_forecast_task.sql)，其中不含已弃用的 `full_result_json`；该字段是历史版本遗留，当前服务不再读写，旧库保留原列即可，不需要为升级补列。仅在回滚到旧版本且该列缺失时，才按 [历史迁移脚本](../../../erp-server/erp-ai/src/main/resources/db/demand_forecast_task_full_result.sql) 处理，执行前须确认目标并备份。回滚删除表会删除任务和结果，须先备份并取得授权。

旧表 `demand_forecast_result` 已停止使用；存量数据库中的旧表可在备份及验证后清理。新结果保存在 `demand_forecast_task`，按计算指纹跨用户复用。批量请求不再持久化：服务端在本次请求内存中保存预测项与任务 ID 的对应关系、请求顺序、数据截止日和等待截止时间，重启后不恢复；用户重新发起时按指纹复用活动任务或成功结果。
