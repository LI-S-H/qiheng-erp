# 工作台缓存与排行

[项目首页](../../../README.md) / [模块总览](../README.md) / [经营工作台](README.md) / 工作台缓存与排行

## 模块概述

经营趋势和商品排行都需要覆盖近 30 天的数据，但变化特征不同，因此使用两套不同的缓存策略：

- **经营趋势**：单位是“某一天 + 某一指标”的金额。一笔退货或改单只影响某一个业务日期，因此采用**按日失效、查询缺口回填、日终校准**即可，不需要存明细。
- **商品排行**：比较的是近 30 天整个滚动窗口的累计销售额和数量。一笔退货/出库既改变总额，还可能改变商品排名；窗口滑动还要剔除 31 天前的旧数据。若每次都实时聚合近 30 天所有订单，首屏成本太高，因此采用**Redis 增量加减分 + 每日全量重建 + 重建窗口缓冲回放**。

## Redis 键与数据结构一览

- **趋势日金额**（TTL / 过期策略：35 天）
  - **Redis Key**：`dashboard:trend:daily-amount:<指标>`
  - **数据结构**：Hash（field = 日期，value = 金额）
- **趋势回填互斥锁**（数据结构：分布式锁 Key；TTL / 过期策略：任务/锁超时控制）
  - **Redis Key**：`dashboard:trend:daily-amount:lock:...`
- **日快照**（TTL / 过期策略：3 天）
  - **Redis Key**：`dashboard:metric:snapshot:<日期>...`
  - **数据结构**：String / JSON 对象（含待处理分项）
- **月快照**（TTL / 过期策略：90 天）
  - **Redis Key**：`dashboard:metric:monthly:...`
  - **数据结构**：String / JSON 对象
- **商品金额排行**
  - **Redis Key**：`dashboard:top-product:sales-amount`
  - **数据结构**：ZSet（member = 商品 ID，score = 金额分值）
  - **TTL / 过期策略**：长期维护，每日重建
- **商品数量排行**（TTL / 过期策略：与金额 ZSet 同步切换）
  - **Redis Key**：`dashboard:top-product:sales-qty`
  - **数据结构**：Hash（field = 商品 ID，value = 数量）
- **临时重建榜**（数据结构：ZSet / Hash；TTL / 过期策略：切换后删除临时键）
  - **Redis Key**：`dashboard:top-product:sales-amount:new` / `...sales-qty:new`
- **重建中标记**（TTL / 过期策略：回放完成后删除）
  - **Redis Key**：`dashboard:top-product:rebuilding`
  - **数据结构**：String（存在即代表正在重建）
- **增量缓冲队列**（TTL / 过期策略：回放后删除）
  - **Redis Key**：`dashboard:top-product:rebuild-buffer`
  - **数据结构**：List（元素为序列化增量参数数组）
- **排行重建锁**（TTL / 过期策略：锁租约机制）
  - **Redis Key**：`dashboard:top-product:rebuild-lock`
  - **数据结构**：Redisson RLock（watchdog 自动续约）

## 整体数据流

```mermaid
flowchart TB
    Commit["业务事务提交<br/>TransactionalEventListener AFTER_COMMIT"] --> Trend["趋势：失效对应日期 Hash field"]
    Trend --> Miss{"读取时缓存是否命中？"}
    Miss -->|命中| Read["直接读取"]
    Miss -->|缺失| Backfill["TrendDailyAmountRefreshService<br/>查 MySQL 该日金额回填（带锁）"]
    Job["每日 00:05 趋势校准"] --> Backfill
    Commit --> Q{"商品排行 Lua 检查 rebuilding 标记"}
    Q -->|不存在| Inc["脚本内 ZINCRBY + HINCRBY<br/>金额 ≤ 0 时同时 ZREM / HDEL"]
    Q -->|存在| Buf["RPUSH 到 rebuild-buffer 队列"]
    Rebuild["每日 01:30 或冷启动重建"] --> Tmp["查近 30 天 DB 写入 :new 临时键"]
    Tmp --> Swap["SWAP Lua：双 EXISTS 校验后 RENAME"]
    Buf --> Replay
    Swap --> Replay["REPLAY Lua：LPOP 回放缓冲 → 更新正式榜 → DEL rebuilding 与 buffer"]
    Inc --> Read
    Replay --> Read2["READ_TOP Lua：一次读取 ZSet 前 N + 对应 Hash 数量"]
```

## 趋势缓存：提交后失效、按需回填与失败边界

1. **提交后失效**：`TrendCacheInvalidationListener` 监听业务侧发布的趋势失效事件（如销售/采购审核、退货审核、已审核单取消等），在数据库事务提交后删除对应业务日期、对应指标维度的缓存 field。监听器在提交后执行，它的失败**不会回滚已经提交的业务订单**。
2. **重试与异常上报**：失效操作带重试（与项目内其他缓存任务对齐为最多 3 次、1s/2s 递增退避）。重试耗尽后通过 MQ 上报系统异常，而不是假装缓存与数据库永远一致。此时对应日期缓存可能仍是旧值，需等待日终校准或人工处理。
3. **查询回填**：读取近 30 天趋势时批量检查日期是否命中；缺失日期通过 `TrendDailyAmountRefreshService` 查询数据库按日汇总（销售、销售退货、采购、采购退货各自口径）并写入 Hash，回填过程使用锁避免同一日期被并发重复回算。
4. **日终校准**：每日 00:05 的定时任务从数据库重新计算“昨天”的四个维度金额并覆盖缓存，修复临近午夜提交、消息延迟等导致的边界漂移。校准失败会记录并上报异常。

## 商品排行：增量更新与全量重建如何不丢数据

排行榜由 ZSet（金额）和 Hash（数量）两个结构组成，最容易出问题的是**重建切换瞬间**与**两个结构写入中途失败**。`TopProductRankCache` 用四段 Lua 脚本把这些步骤收敛成原子操作：

### 1. 增量写入或转存缓冲（`ADJUST_OR_BUFFER_SCRIPT`）

业务订单在事务提交后触发 `TopProductRankAdjustEvent`（正数加销售额/销量，负数扣减），进入同一个 Lua 脚本：

- 若 `EXISTS rebuilding` 为 1：把整批增量参数 JSON 通过 `RPUSH` 放入 `rebuild-buffer` 并返回 `0`，**不碰正式榜**。
- 若不在重建：在同一个脚本内对每个商品执行 `ZINCRBY` 累加金额、`HINCRBY` 累加数量；若金额 `newScore <= 0` 同时执行 `ZREM` 和 `HDEL`，避免留下金额为 0 或负数的脏榜项。

把“判断重建标记”和“写榜/入队”放在同一个 Lua 里，杜绝了“刚判断完不在重建、还没写榜就被全量切换覆盖”的竞态窗口。

### 2. 全量重建与临时键原子切换（`SWAP_SCRIPT`）

重建任务先通过 Redisson `rebuild-lock`（watchdog 自动续期，进程崩溃自动释放）保证多实例只有一个在跑，并写入 `rebuilding` 标记：

1. 从数据库查询近 30 天真实销售汇总（分页/批量加载），写入临时键 `:new`。
2. 执行切换脚本：先同时校验金额和数量的两个 `:new` 临时键都存在（`EXISTS` 双校验），再执行 `RENAME` 覆盖正式键。如果任一临时键缺失，不执行切换并清理残留，避免“金额榜已换、数量榜还是旧的”半切换状态。

### 3. 缓冲回放与关闭窗口（`REPLAY_AND_CLOSE_REBUILD_SCRIPT`）

切换完成后，在同一个 Lua 脚本内循环 `LPOP` 队列中的增量事件逐条执行与增量脚本相同的加减分逻辑，**全部回放完后才 `DEL rebuilding` 标记和 `DEL` 缓冲队列**。因为 Redis Lua 执行具有原子性（脚本执行期间不穿插其他命令），即使重建又触发了新事件，新事件也会等回放脚本结束、看到标记已清除后直接写正式榜，不会漏掉最后一批缓冲。

若重建过程发生不可恢复的异常，系统保留 `rebuilding` 标记与未回放的缓冲队列并记录告警，避免把不完整的新榜或错误回放推向线上。

### 4. 同快照读取（`READ_TOP_SCRIPT`）

读取排行时在一个脚本内完成 `ZREVRANGE`（取前 N 名及分数）并对每个 member `HGET` 数量，确保金额和数量取自同一时刻，不会读到“新金额配旧数量”。商品名称、编码与当前可用库存由查询方事后查库补齐——**30 天累计销售额与当前库存代表不同时间维度，不能用当前库存去解释 30 天销量**。

## 边界与取舍

- 这套机制追求**最终一致与高可用**：正常路径下首屏排行读取为 O(log N) 级别的 Redis 操作，不在请求线程做 30 天 SQL 聚合。
- 极端故障（Redis 长时间不可用、重建多次失败、回放脚本异常）下，缓存仍可能与数据库存在短暂偏差，需要依赖每日重建、冷启动重建或人工触发校准恢复。

## 实现参考

- 排行缓存与四段 Lua：`erp-server/erp-dashboard/src/main/java/com/qiheng/erp/dashboard/cache/TopProductRankCache.java`
- 趋势缓存与回填：`cache/TrendDailyAmountCache.java`、`cache/TrendDailyAmountRefreshService.java`、`cache/TrendCacheInvalidationListener.java`
- 快照与任务：`cache/PrevValueCache.java`、`job/DashboardDailySnapshotJob.java`、`job/DashboardMonthlySnapshotJob.java`
