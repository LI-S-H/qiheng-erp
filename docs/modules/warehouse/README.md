# 仓储管理

[项目首页](../../../README.md) / [模块总览](../README.md) / 仓储管理

## 模块概述

仓储管理负责仓库档案、入库作业、出库作业、库存调整以及库存余额与库存流水的维护。它是采购、销售和退货共同依赖的执行层：**业务单据决定“要做什么”，仓库作业单记录“执行什么”，库存余额与流水记录“实际发生了什么”**。

## 核心数据模型与职责分层

- **仓库档案**：数据表：`warehouse`；职责：仓库基本信息、启停状态
- **入库作业**
  - **数据表**：`inbound_bill`、`inbound_bill_item`
  - 记录待入库/已入库商品、数量、合格与不合格数量及来源关联
- **出库作业**
  - **数据表**：`outbound_bill`、`outbound_bill_item`
  - 记录待出库/已出库商品、数量及来源关联
- **库存余额**
  - **数据表**：`warehouse_stock`
  - 按“仓库 + 商品”唯一维护实物数量 `stock_qty` 与锁定数量 `locked_qty`
- **库存流水台账**
  - **数据表**：`stock_bill`、`stock_bill_item`
  - 记录每一次库存变动的类型、录入方式、数量与关联单据，用于对账追溯

流水与台账查询统一由 `StockBillService` 提供，支持按单据类型（`bill_type`）和录入方式（`entryMode`）筛选：

- **单据类型 `StockBillType`**：`PURCHASE_IN`（采购入库）、`SALES_OUT`（销售出库）、`PURCHASE_RETURN`（采购退货出库）、`SALES_RETURN`（销售退货入库）、`ADJUST_IN`（调整入库）、`ADJUST_OUT`（调整出库）。
- **录入方式 `EntryMode`**：`SOURCE_GENERATED`（来源单生成）、`MANUAL_SUPPLEMENT`（手工补录）、`MANUAL_ADJUSTMENT`（手工调整）。

## 三类数量口径

- **实物库存 `stock_qty`**：仓库账面上实际存放的商品数量。
- **锁定库存 `locked_qty`**：已被销售订单预占或采购退货审核预占的数量，不是可自由支配的量。
- **可用库存 `stock_qty - locked_qty`**：还能承诺给其他业务的最大数量。库存为负或锁定异常都需要结合流水和来源单排查。

## 仓库作业状态机与来源回写

`inbound_bill` 和 `outbound_bill` 共用 `StockBillStatus`：`DRAFT` → `PENDING_CONFIRM` → `CONFIRMED`，未确认前可流转至 `CANCELLED`。

```mermaid
flowchart TB
    subgraph Src["四类来源与手工作业"]
        direction LR
        S1["采购订单"] -->|入库| INB["入库作业<br/>inbound_bill"]
        S4["销售退货"] -->|入库| INB
        S2["销售订单"] -->|出库| OUTB["出库作业<br/>outbound_bill"]
        S3["采购退货"] -->|出库| OUTB
    end

    INB --> P1["PENDING_CONFIRM 待确认"]
    OUTB --> P1
    P1 -->|仓库确认 confirmBill| TX["数据库事务内执行：<br/>1. 校验状态与剩余数量<br/>2. 更新 warehouse_stock 余额<br/>3. 写 stock_bill 库存流水<br/>4. 回写来源单履约进度"]
    P1 -->|未确认时取消| Can["CANCELLED"]
    TX --> Ports["按来源类型分发到对应回写适配器<br/>采购回写 / 销售回写 / 两类退货回写"]
    style Src fill:#f8fafc,stroke:#cbd5e1
```

来源关联通过 `source_type` + `source_id` + 明细级 `source_item_id` 表达。例如一条出库流水，先通过出库作业单的 `source_type` 判断它属于销售订单还是采购退货，再按 `source_id` 找到原单，用 `source_item_id` 核对到具体明细行——不能只凭 ID 大小猜测单据类型。

### 来源回写端口（解耦设计）

仓储模块不直接修改采购、销售和退货的表，而是定义来源回写端口（Port），由各业务模块提供适配器实现：

- **采购订单**（库存方向：入库）
  - **来源回写适配器**：`PurchaseInboundWritebackPort`（erp-purchase）
  - **回写内容**：累计明细已入库量、推进订单状态、累加评分计价基数 `score_basis_amount`
- **销售订单**（库存方向：出库）
  - **来源回写适配器**：`SalesOutboundWritebackPort`（erp-sales）
  - **回写内容**：累计已出库量、扣减本单预占、推进出库状态
- **采购退货**（库存方向：出库）
  - **来源回写适配器**：`PurchaseReturnOutboundWritebackPort`（erp-return）
  - **回写内容**：累计退货已执行量并推进退货单状态
- **销售退货**（库存方向：入库）
  - **来源回写适配器**：`SalesReturnInboundWritebackPort`（erp-return）
  - **回写内容**：累计退回入库量并推进退货单状态

回写与库存余额更新、流水写入处于**同一个数据库事务**：任一步失败（含来源单乐观锁冲突）整体回滚，不会出现“库存扣了但订单进度没更新”的半提交状态。

## 手工入库、出库与库存调整

除来源单自动生成的作业单外，仓储模块也支持仓库直接创建 `DRAFT` 作业或调整单（对应 `MANUAL_SUPPLEMENT`、`MANUAL_ADJUSTMENT` 录入方式和 `ADJUST_IN` / `ADJUST_OUT` 类型）：

- 手工创建的待确认作业在确认时同样走统一的 `confirmBill` 事务流程，更新 `warehouse_stock` 并写 `stock_bill` 流水；没有外部业务来源时跳过来源回写。
- 来源单生成的作业（`SOURCE_GENERATED`）不能脱离来源随意改数量或当作手工单删除，取消时也需要与来源单状态及预占处理协同（详见采购、销售、退货模块的取消规则）。
- 若入库前某商品在该仓库尚无 `warehouse_stock` 记录，确认入库需要在事务内安全创建余额行，不能假设加锁时行一定存在。

## 事务一致性与对账排查

排查库存差异时，按以下顺序核对四方数据，而不是只对比订单总数：

1. **来源单累计量**：如采购明细 `inbound_qty`、销售明细出库数量，代表业务侧认定的履约进度。
2. **作业单状态与本次数量**：是否处于 `CONFIRMED`，是否存在一张来源单拆成多张未确认作业。
3. **库存流水（`stock_bill` / `stock_bill_item`）**：是否有对应 `source_item_id` 的入账/出账记录，实物数量只应按已确认流水变动。
4. **当前余额与锁定量（`warehouse_stock`）**：剩余未出库数量是否仍包含在 `locked_qty` 中；总锁定里是否混有其他待发订单或采购退货的预占。

## 实现参考

- 入库与出库作业：`erp-server/erp-warehouse/src/main/java/com/qiheng/erp/warehouse/service/impl/InboundBillServiceImpl.java`、`OutboundBillServiceImpl.java`
- 余额与流水查询：`WarehouseStockServiceImpl.java`、`StockBillServiceImpl.java`
- 预占与来源锁支持：`service/support/WarehouseStockReservationSupport.java`、`WarehouseStockLockSupport.java`、`SourceOperationLockSupport.java`
