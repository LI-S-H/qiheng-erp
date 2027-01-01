# 供应商评分

[项目首页](../../../README.md) / [模块总览](../README.md) / [采购管理](README.md) / 供应商评分

## 模块概述

采购选品和工作台供应商排行都需要一个可比较的供应商表现指标，但仓库每次确认入库首先必须快速、准确地完成库存入账。如果在收货事务里同步扫描供应商近半年的订单来算分，既拉长收货响应，又会在同一供应商连续到货时重复计算。

因此本模块将**评分事实计算与业务收货事务解耦**：库存与履约进度在业务事务内完成，评分通过“Redis Pending 合并窗口 + RocketMQ 延迟消息 + 定时校正”异步重算，并配合 Redisson 锁、数据库乐观锁和幂等缓存保证并发与重投安全。

## 四个评分维度与公式

所有分数底层以 `INT × 100`（即 0～10000 的整数）存储和计算，展示时除以 100 还原为百分制，采用四舍五入（`HALF_UP`）。

- **价格 `priceScore`**（权重：30%）
  - **统计口径**：有效报价（关系启用、`quote_valid_until` 不早于业务日期、商品参考采购价非空）
  - **公式（结果截断在 0～10000）**：供货价格分 = `min(10000, round(参考采购价 × 10000 / 报价))`
- **交付 `deliveryScore`**（权重：30%）
  - **统计口径**：承诺到货日 `expected_arrival_date` 满足 `业务日期 - 180 天 ≤ 到货日 < 业务日期`（即前 180 天、不含当天）的已审核/部分入库/已全入库订单
  - **公式（结果截断在 0～10000）**：交付分 = `round(clamp((应交金额 - 逾期罚额) / 应交金额 × 10000, 0, 10000))`
- **质量 `qualityScore` / `supplierQualityScore`**（权重：30%）
  - **统计口径**：`fully_received_at` 在 `业务日期 00:00 - 179 天` 至业务日结束之间**完全入库**（`INBOUND_DONE`）的订单，按入库确认批次汇总合格金额与不合格金额
  - **公式（结果截断在 0～10000）**：质量分 = `round(合格金额 × 10000 / (合格金额 + 不合格金额))`
- **服务 `serviceScore`**（权重：10%）
  - 统计口径：人工维护的供应商服务评分
  - 公式（结果截断在 0～10000）：直接使用人工录入值

计算中任一维度为 `null`（例如没有任何有效报价，或统计窗口内没有有效样本），综合分返回 `null` 且评分状态记为 `NOT_READY`，**不会当成 0 分参与排名**。

### 两个容易踩坑的边界

1. **180 天窗口两端不是同一时刻**：
   - 交付看的是**承诺到货日**，区间 `[今天 - 180 天, 今天)`，不含今天。今天才承诺到货的订单尚未到期，今天不进入交付分母，明天才进入。
   - 质量看的是**实际完全入库时间**，区间从 `今天 - 179 天` 零点起（含今天）。今天承诺到货且今天全部入库的订单，今天即可计入质量。
2. **交付罚额不是拍脑袋扣固定分，而是按批次逾期天数阶梯折算金额**：
   已确认入库批次按入库单 `confirmed_at` 与承诺到货日之差计算逾期天数，未到货数量按业务日期计算逾期天数：

- **`days ≤ 0`（按期）**（罚率系数（每 100 单位数量中的罚额比例）：0%）
- **`1 ≤ days ≤ 3`**（罚率系数（每 100 单位数量中的罚额比例）：25%）
- **`4 ≤ days ≤ 7`**（罚率系数（每 100 单位数量中的罚额比例）：50%）
- **`8 ≤ days ≤ 15`**（罚率系数（每 100 单位数量中的罚额比例）：75%）
- **`days > 15`**（罚率系数（每 100 单位数量中的罚额比例）：100%）

   明细行罚额 = `明细金额 × Σ(批次数量 × 罚率系数) / (明细数量 × 100)`。除法保留 32 位小数精度避免批次舍入误差，只在最终算交付分时四舍五入为整数。若入库单价快照无效、质检数量对不上或数量越界，该订单作为异常样本整单跳过并记日志，不污染聚合结果。

### 供货推荐分与供应商综合分

两者共用 30% / 30% / 30% / 10% 权重，区别在于价格与质量的聚合粒度（对应 `AggregateScoreCalculator` 的两个方法）：

- **供货推荐分 `recommendScore`**（存在 `supplier_product` 上）：用**该供货关系自己的价格分**和**该供货关系对应商品的质量分**，加上供应商级交付分与服务分加权。
  回答的问题是：“这件具体商品，从这家供应商买划不划算、稳不稳？”
- **供应商综合分 `overallScore`**（存在 `supplier` 上）：价格分先按各有效供货关系的累计计价基数 `score_basis_amount`（分）做加权平均：`Σ(basis_i × priceScore_i) / Σ(basis_i)`，质量分用供应商全局合格金额汇总，再与供应商级交付、服务分加权。
  回答的问题是：“这家供应商整体履约表现排第几？”

`score_basis_amount` 在每次确认入库回写采购单时按实收计价金额同步累加（使用 `BigInteger` 做加权分子，防止历史大额累计 × 分值溢出 `long`）。

### 手算示例

假设某供应商业务日已确定：

- 有效供货关系只有 1 条，商品参考采购价 10.00 元（存 `1000` 分），报价 11.11 元（存 `1111` 分）→ 供货价格分 `round(1000 × 10000 / 1111) = 9001`，即 **90.01 分**。
- 180 天交付窗口应交金额 10,000 元，其中一笔 2,000 元货款逾期 2 天（罚率 25%），罚额 `2000 × 0.25 = 500` 元 → 交付分 `9500`（95 分）。
- 179 天质量窗口合格金额 96,000 元、不合格金额 4,000 元 → 质量分 `9600`（96 分）。
- 人工服务分 **80** 分（存 `8000`）。

底层按 `INT × 100` 整数计算加权和：`9001 × 0.3 + 9500 × 0.3 + 9600 × 0.3 + 8000 × 0.1 = 2700.3 + 2850 + 2880 + 800 = 9230.3`，四舍五入后综合分为 `9230`，即 **92.30 分**。若任一维度缺失，综合分为 `NOT_READY`。

## 触发来源与异步合并架构

### 评分触发类型

`TriggerType` 定义了六类触发：报价/参考价变更（`PRICE_TRIGGER`）、人工调整服务分（`SERVICE_TRIGGER`）、完全入库（`INBOUND_TRIGGER`）走事件或同步路径；报价到期扫描（`QUOTE_EXPIRED_TRIGGER`）、每日兜底（`DAILY_TRIGGER`）由定时任务触发；5 分钟窗口内多类事件合并后以 `MERGED` 语义批量处理。

完全入库事件的入口在 `PurchaseOrderServiceImpl`：订单状态推进到 `INBOUND_DONE` 后，先在同一事务内刷新供应商平均到货周期（按近 180 天完全入库单金额加权）并提交事务，随后在 `TransactionSynchronization.afterCommit()` 中调用 `ScoreRecalcPendingService.mergeAndScheduleFire`。这保证消费者稍后查询数据库时一定能看到已提交的入库事实。如果 afterCommit 投递抛异常，只记错误日志、不回滚已完成的入库，交给每日校正补齐。

### 五分钟合并与延迟重算时序

合并窗口由 Redis 中按供应商维度的 Pending 快照（`PendingSnapshot`）维护，包含 `batchNo`、来源采购单列表 `sourceRefs` 和计划触发时间 `scheduledFireAt`：

```mermaid
sequenceDiagram
    participant W as 入库回写回调
    participant M as 合并服务
    participant R as Redis Pending
    participant Q as RocketMQ
    participant C as 评分消费者
    participant DB as MySQL 评分表

    W->>M: A单 10:00 完全入库
    M->>R: 加锁建批次 B1（10:05 到期）
    M->>Q: 发送第9级延迟消息（5分钟）
    Note over M,Q: 投递失败则清理挂起状态并抛异常<br/>已提交入库不回滚，留待每日校正

    W->>M: B、C 单在 10:04 前完成
    M->>R: 合并来源单号，不改到期时间

    Q-->>C: 10:05 延迟消息触发
    C->>C: 获取供应商 Redisson 锁
    C->>R: 按 batchNo 匹配 Pending
    alt 批次匹配有效
        C->>DB: 锁内重算并提交评分
        C->>R: 提交后按批次原子删除
    else 批次已失效
        C-->>Q: 确认消费并跳过旧消息
    end
```

关键参数与设计取舍（见 `SupplierScoreConstants` 与 `ScoreRecalcPendingService`）：

- **合并窗口 `MERGE_WINDOW_MS`**
  - **值**：5 分钟（300,000 ms）
  - **取舍说明**：首事件决定窗口结束时间，后续事件只合并不续期，避免连续到货导致评分永远不落库
- **MQ 延迟等级 `MQ_DELAY_LEVEL_5MIN`**（值：9）
  - **取舍说明**：RocketMQ 默认延迟表中第 9 级为 5 分钟，第 8 级是 4 分钟——不能选低一级导致合并窗口未结束就提前触发
- **Pending TTL `PENDING_TTL_MS`**（值：24 小时）
  - **取舍说明**：覆盖消息消费重试周期；过期后新事件可开启新窗口
- **超时窗口接管**
  - **值**：当前时间超过 `scheduledFireAt + 5 分钟`
  - **取舍说明**：说明旧窗口的延迟消息迟迟未消费；新事件会把旧窗口未处理的 `sourceRefs` 继承到新批次，旧 `batchNo` 的消息随后到达时因匹配不上新批次而跳过，不会误删新数据

`syncSend` 使用生产者默认发送超时和内建重试，RocketMQ 模板消息序列化统一交给框架 `RocketMQMessageConverter`，避免应用自定义 ObjectMapper（Long 转 String）与消费端默认转换器不一致。

## 并发锁、幂等与失败恢复

评分链路并发安全由四层机制叠加：

1. **Redisson 分布式锁**：
   - Pending 合并入口持锁修改 Redis 快照，防止并发事件同时创建窗口、重复投递延迟消息。
   - 消费者（`SupplierScoreFireConsumer`）和每日校正单供应商重算都使用 `SupplierScoreRedisKeys.lockKey(supplierId)` 串行化同一供应商的重算。
2. **数据库行锁与乐观锁**：重算更新 `supplier` 和 `supplier_product` 时先 `lockByIdForUpdate` 锁定供应商行，更新评分字段时校验 `version` 版本号（`update != 1` 抛异常回滚），确保同一批次内多项评分一致落库。只有指标真实发生变化才写变更记录，避免综合分重算连带误记未变化的指标日志。
3. **质量金额增量缓存的幂等 Lua**：白天完全入库的质量增量维护在 Redis Hash（规则版本 `quality-amount-v2`，TTL 24 小时），通过 Lua 脚本原子执行：
   - 检查 `PTTL` 和 `ruleVersion` 一致，否则返回缓存未命中，调用方回退查库重建；
   - 用 `applied:{orderId}` 标记字段判断该订单是否已计入——若已存在直接返回 `ALREADY_APPLIED`，**防止重投或重复触发造成质量金额重复累加**；
   - 未计入则原子累加合格/不合格金额并写入标记。读取与重建均带供应商 Redisson 锁（`tryLock(5s)`），锁失败明确报“繁忙请重试”而不是无锁脏读。
4. **失败语义**：
   - 首次投递 MQ 失败：清理刚写入的挂起状态，给后续事件重新调度的机会；已提交的收货业务不受影响。
   - 消费重算抛异常：保留 Redis Pending 不删除，把异常重新抛给 MQ 触发消息重投；因为重算具备数据库行锁和幂等保护，重复执行不会产生额外业务单据。
   - 数据库已提交但 Redis Pending 清理失败：下一轮重算只是再算一次相同事实，结果收敛，不会重复累加（增量缓存有 `applied:` 去重）。

## 定时校正与补偿任务

由于异步链路依赖 Redis 和 RocketMQ 可用，系统提供两个 `Asia/Shanghai` 时区的定时兜底（默认配置开启与否取决于部署环境开关）：

- **每日 01:30**
  - **任务**：到期报价处理 `QUOTE_TASK_NO`
  - 找出 `quote_valid_until` 等于昨天（已到期）的供货关系，逐供应商重算价格分与推荐分
  - **锁与失败处理**：单供应商 `tryLock(5s)`；单个失败不阻断其他供应商
- **每日 02:00**
  - **任务**：每日评分校正 `DAILY_TASK_NO`
  - 分页（每页 100 条）拉取全部启用供应商，重算完整四维评分事实（覆盖部分入库、跨日窗口滚动、迟到消息等）
  - **锁与失败处理**：全局锁 `supplier:score:daily:lock`（`tryLock(0)` 防多实例并发跑批）+ 单供应商锁；单供应商失败计数并汇总上报

此外，商品参考采购价变更（`ProductReferencePriceChangeHandlerImpl`）和服务分人工修改（`SERVICE_TRIGGER`）也会触发对应供应商的价格/综合分重算。

## 工作台如何读取评分

工作台本身**不触发也不计算评分**，只读取采购模块落库的权威结果（`DashboardSupplierPerformanceLoader`）：

- 过滤条件：供应商已启用（`status = 1`）且评分状态为 `score_status = READY`（即综合分已就绪，非 `NOT_READY`）。
- 排序与数量：按综合分降序取前 10 名。
- 展示换算：数据库中的 `INT × 100` 值（如 `9230`）展示时除以 100 还原为 `92.30` 分。

因此“采购刚完全入库但工作台还没显示新分数”是正常现象：完整入库后需要等 5 分钟合并窗口到期、消费者重算提交、供应商状态变为 `READY` 且进入前十名，刷新工作台后才会更新。

## 实现参考

- 评分计算：`erp-server/erp-purchase/src/main/java/com/qiheng/erp/purchase/service/scoring/`（`PriceScoreCalculator`、`DeliveryScoreCalculator`、`QualityScoreCalculator`、`AggregateScoreCalculator`、`SupplierScoreFactsAggregationService`）
- 合并与消费：`service/support/ScoreRecalcPendingService.java`、`mq/SupplierScoreFireConsumer.java`
- 质量幂等缓存：`service/scoring/SupplierQualityAmountCacheService.java`
- 重算与校正：`service/impl/SupplierScoreRecalculateServiceImpl.java`、`job/SupplierScoreScheduledJob.java`
