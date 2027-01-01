# 销售管理

[项目首页](../../../README.md) / [模块总览](../README.md) / 销售管理

## 模块概述

销售管理维护客户、销售订单与发货进度。其核心设计是把**“接单承诺”与“实物出库”分离**：订单提交时通过锁定库存预占可用量，审核生成待出库作业，仓库分批确认出库时才扣减实物库存并同步释放对应预占。

## 销售订单状态机

状态枚举：`DRAFT`（草稿）、`SUBMITTED`（已提交/待审核）、`APPROVED`（已审核）、`PARTIAL_OUTBOUND`（部分出库）、`OUTBOUND_DONE`（全部出库）、`CANCELLED`（已取消）。

```mermaid
stateDiagram-v2
    [*] --> DRAFT : 创建草稿
    DRAFT --> SUBMITTED : 提交并预占库存
    SUBMITTED --> APPROVED : 审核生成待出库单
    APPROVED --> PARTIAL_OUTBOUND : 首批确认出库
    APPROVED --> OUTBOUND_DONE : 一次全部确认出库
    PARTIAL_OUTBOUND --> OUTBOUND_DONE : 全部确认出库
    DRAFT --> CANCELLED : 取消
    SUBMITTED --> CANCELLED : 取消并释放预占
    APPROVED --> CANCELLED : 无出库事实时取消
    OUTBOUND_DONE --> [*]
    CANCELLED --> [*]
```

### 编辑与取消的状态限制

- **编辑（`PUT /{id}`，权限 `sales:manage`）**
  - **允许的状态**：`DRAFT`、`SUBMITTED`
  - **关键约束**：`SUBMITTED` 已锁定库存，**不允许更换出库仓库**（换仓需取消重开），且预计发货日期不能为空或早于今天；`DRAFT` 未预占可改仓库
- **提交（`POST /{id}/submit`）**：允许的状态：`DRAFT`；关键约束：校验可用库存并在事务内预占
- **审核（`POST /{id}/approve`）**：允许的状态：`SUBMITTED`；关键约束：生成待确认销售出库作业单
- **取消（`POST /{id}/cancel`，权限 `sales:manage`）**
  - **允许的状态**：`DRAFT`、`SUBMITTED`、`APPROVED`（且无已确认出库单）
  - **关键约束**：已 `CANCELLED` 幂等直接返回；释放本单预占；已发生出库的订单不可直接取消

## 库存预占、行锁与防超卖

可用库存统一按 **`可用量 = warehouse_stock.stock_qty - warehouse_stock.locked_qty`** 计算。销售提交和 `SUBMITTED` 订单编辑回算预占时，在数据库事务内执行以下步骤：

1. **明细商品 ID 去重并升序排序**：对同一订单内重复商品先合并，再按固定顺序访问库存行，降低两张多商品订单交叉加锁产生死锁的概率。
2. **库存行加排他锁（`SELECT ... FOR UPDATE`）**：锁定当前仓库对应商品的库存行。其他并发事务必须等待该行锁释放后，才能读取到最新 `stock_qty` 和 `locked_qty`。
3. **锁内重算可用量并预占**：基于加锁后读到的最新余额判断 `可用量 ≥ 本次需要新增预占的量`。数量不足或乐观锁版本不匹配直接抛异常回滚；`WarehouseStockLockSupport` 将 MySQL 1205（锁等待超时）转换为明确的业务提示。
4. **同事务更新余额与明细锁定量**：`locked_qty` 与订单明细已锁数量一起提交，任何一步失败整体回滚。

注意：**“预占”不等于扣减实物库存**。提交预占只增加 `locked_qty`，账面 `stock_qty` 不变；因此 30 件新订单在页面上看到“账面 100、锁定从 20 变 50”，可用量立刻从 80 降到 50，其他订单无法抢走这部分货物。

预占的产生、释放与消耗路径如下（所有变动都在对应数据库事务内完成）：

```mermaid
flowchart TB
    D["销售订单 DRAFT"] -->|"提交预占"| P["增加锁定量 locked_qty<br/>账面不变，可用量下降"]
    P -->|"审核生成出库单"| A["待出库作业<br/>锁定量保持不变"]
    A -->|"确认出库 X 件"| C["消耗预占并发货<br/>账面减 X · 锁定减 X（可用量不变）"]
    C -->|"全部发完"| Done["OUTBOUND_DONE"]

    P -->|"取消订单"| R["释放剩余预占<br/>锁定量减少，可用量恢复"]
    A -->|"无出库取消"| R
    R --> X["CANCELLED"]

    classDef lock fill:#fff4df,stroke:#b17b35,color:#684410
    classDef ok fill:#e3f4ee,stroke:#31795e,color:#114234
    class P,A lock
    class Done,X ok
```

## 分批出库与来源回写

仓库确认出库时，`OutboundBillServiceImpl` 在同一事务内：

1. 校验出库作业单处于 `PENDING_CONFIRM` 且本次实发数量不超过剩余待出数量；
2. 扣减 `warehouse_stock.stock_qty` 和对应的 `locked_qty`（释放本单预占），写入库存流水；
3. 通过来源回写适配器（`SalesOutboundWritebackPort`）更新销售明细累计出库量与订单状态（`PARTIAL_OUTBOUND` / `OUTBOUND_DONE`）。

因为**实物 `stock_qty` 与本单锁定 `locked_qty` 同时减少相同数量**，可用量 `stock_qty - locked_qty` 不会因为发货而再次下降——预占的那部分可用量在提交时已经消耗过一次了。

### 手算示例

东仓原有账面 100 件、其他订单已锁定 20 件，客户再订 30 件并分两批出库（期间无其他库存变动）：

- **提交前**：账面 `stock_qty`：100；总锁定 `locked_qty`：20；本单剩余待发：0；可用库存（账面−锁定）：80
- **提交并预占 30 件**：账面 `stock_qty`：100；总锁定 `locked_qty`：50；本单剩余待发：30；可用库存（账面−锁定）：50
- **审核生成出库作业**：账面 `stock_qty`：100；总锁定 `locked_qty`：50；本单剩余待发：30；可用库存（账面−锁定）：50
- **第一批确认出库 10 件**：账面 `stock_qty`：90；总锁定 `locked_qty`：40；本单剩余待发：20；可用库存（账面−锁定）：50
- **第二批确认出库 20 件**：账面 `stock_qty`：70；总锁定 `locked_qty`：20；本单剩余待发：0；可用库存（账面−锁定）：50

如果另一张订单也想订 60 件，即便看到账面还有 90 件，也只能按可用量 50 件判断为库存不足——这正是“账面够但接不了单”的业务原因。追查具体被谁占用时，可结合 AI 查询库存余额、锁定和来源单据（见[AI 智能体](../ai/README.md)）。

## 并发取消、编辑与出库互斥

销售 `update` 与 `cancel` 使用 `SourceOperationLockSupport` 按 `SourceType.SALES_ORDER` + 订单 ID 获取 Redisson 来源单分布式锁：

- 锁必须在数据库事务内获取（`tryLock(5s)`），通过 `TransactionSynchronization.afterCompletion` 在事务提交或回滚后才释放，保证锁释放时数据库状态已经对其他事务可见。
- 拿到锁后**二次查询订单并复核版本与状态**（防 TOCTOU：锁前检查通过、等待锁期间已被另一线程审核）。
- `APPROVED` 取消先取来源单锁再处理关联出库单，与仓库确认出库加锁顺序保持一致，避免跨资源死锁；循环内若发现任何出库单已 `CONFIRMED` 立即拒绝取消。

## 与其他模块的关系

- [仓储管理](../warehouse/README.md)：执行出库确认、维护余额与流水，仓库模块通过端口接口回写销售，不反向耦合销售状态机实现。
- [退货管理](../returns/README.md)：已出库商品退回走销售退货逆向入库，可退上限取原单已出库量。
- [供应商评分](../purchase/supplier-scoring.md) 与 [经营工作台](../dashboard/README.md)：工作台销售卡片与趋势按审核时间、审核后状态统计订单金额，并扣减销售退货净额（口径见工作台文档）。

## 实现参考

- 销售服务：`erp-server/erp-sales/src/main/java/com/qiheng/erp/sales/service/impl/SalesOrderServiceImpl.java`
- 销售出库回写与锁支持：`erp-sales/.../SalesOutboundWritebackPort.java`、`erp-warehouse/.../WarehouseStockLockSupport.java`、`SourceOperationLockSupport.java`
- 出库作业服务：`erp-server/erp-warehouse/src/main/java/com/qiheng/erp/warehouse/service/impl/OutboundBillServiceImpl.java`
