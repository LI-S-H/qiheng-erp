---
knowledgeType: PROCESS
processCode: OUTBOUND
operationCode: ""
name: "出库业务流程"
aliases:
  - "出库单流程"
  - "销售出库"
  - "采购退货出库"
  - "调整出库"
description: "仓储出库单从草稿、待确认到确认扣减库存或取消的流程，覆盖销售出库、采购退货出库和调整出库来源、锁定库存与库存扣减规则。"
---

# 出库业务流程

## 业务用途

出库单用于确认商品实际离开仓库并扣减库存。出库类型包括销售出库（SALES_OUT）、采购退货出库（PURCHASE_RETURN）和调整出库（ADJUST_OUT）。销售出库由销售订单审核生成，采购退货出库由采购退货单审核生成，调整出库人工创建。

## 完整状态机

```mermaid
stateDiagram-v2
    direction TB

    state "草稿" as DRAFT
    state "待确认" as PENDING_CONFIRM
    state "已确认" as CONFIRMED
    state "已取消" as CANCELLED

    [*] --> DRAFT : 人工创建草稿
    [*] --> PENDING_CONFIRM : 来源销售订单或采购退货单审核生成
    DRAFT --> DRAFT : 编辑草稿
    DRAFT --> PENDING_CONFIRM : 提交
    PENDING_CONFIRM --> PENDING_CONFIRM : 修改数量或备注
    PENDING_CONFIRM --> CONFIRMED : 仓库确认出库
    DRAFT --> CANCELLED : 取消手工草稿
    PENDING_CONFIRM --> CANCELLED : 取消手工或调整出库单，系统单随来源单取消
    CONFIRMED --> [*]
    CANCELLED --> [*]
```

## 状态含义与允许操作

| 状态 | 含义 | 允许操作 |
|---|---|---|
| DRAFT | 手工出库草稿；ADJUST_OUT 草稿即预占锁定库存 | 编辑、提交、取消 |
| PENDING_CONFIRM | 待仓库确认出库，尚未扣减账面库存 | 修改数量/备注、确认出库、取消（系统来源单生成需由来源单取消） |
| CONFIRMED | 已确认出库，已扣减库存并生成负数流水 | 查询 |
| CANCELLED | 已取消，不扣减库存；ADJUST_OUT 释放预占 | 查询 |

## 状态转换条件

- 创建：销售出库由销售订单审核生成 PENDING_CONFIRM；采购退货出库由采购退货单审核生成 PENDING_CONFIRM；调整出库人工创建为 DRAFT。
- 预占库存：调整出库草稿创建时立即预占 locked_qty，编辑按差额重算，取消释放；销售出库锁定由销售订单提交产生；采购退货出库锁定由采购退货单审核产生。
- 编辑：仅 DRAFT/PENDING_CONFIRM 可编辑且需版本号；PENDING_CONFIRM 不允许增删明细或更换商品。
- 提交：仅 DRAFT 可提交为 PENDING_CONFIRM。
- 确认：仅 PENDING_CONFIRM 可确认；要求明细非空、本次数量大于 0、来源剩余量足够、库存行存在且 stock_qty 和 locked_qty 均不小于本次数量。
- 取消：DRAFT/PENDING_CONFIRM 可取消；系统生成的销售出库单、采购退货出库单不得在仓储直接取消，须由来源单取消。

## 操作产生的业务影响

- 确认出库：扣减 warehouse_stock.stock_qty 和 locked_qty，写负数库存流水并记录前后数量。
- 销售出库：回写销售订单明细 outbound_qty，推进 PARTIAL_OUTBOUND 或 OUTBOUND_DONE，未完成自动生成下一张剩余数量待确认出库单。
- 采购退货出库：回写采购退货单明细 processed_qty，推进 PARTIAL_EXECUTED 或 COMPLETED，未完成自动生成下一张待确认出库单且不重复预占。
- 调整出库取消：释放草稿/待确认阶段预占的 locked_qty。
- 销售退货不经过出库流程，采购退货不经过入库流程。

## 相关模块及单据

- 仓储模块：出库单、出库明细、仓库库存余额与锁定、库存流水。
- 销售模块：销售订单及明细。
- 退货模块：采购退货单及明细。
- 基础资料：仓库、商品存在性校验。

## 异常情况和限制

- 确认出库时库存余额或锁定库存不足、本次数量为 0 或来源剩余量不足会失败。
- 手工补录的 SALES_OUT/PURCHASE_RETURN 没有自动预占来源，确认仍要求 locked_qty 大于等于本次数量，无锁定时无法确认。
- 不存在确认后的撤销确认、红冲或删除接口；调整出库不是普通可逆操作。
- 当前智能体没有出库确认、取消或创建工具，只能只读查询。
