---
knowledgeType: PROCESS
processCode: INBOUND
operationCode: ""
name: "入库业务流程"
aliases:
  - "入库单流程"
  - "采购入库"
  - "销售退货入库"
  - "调整入库"
description: "仓储入库单从草稿、待确认到确认增加库存或取消的流程，覆盖采购入库、销售退货入库和调整入库来源、状态流转、数量与库存影响。"
---

# 入库业务流程

## 业务用途

入库单用于确认商品实际进入仓库并增加库存。入库类型包括采购入库（PURCHASE_IN）、销售退货入库（SALES_RETURN）和调整入库（ADJUST_IN）。其中采购入库由采购订单审核生成，销售退货入库由销售退货单审核生成，调整入库人工创建。

## 完整状态机

```mermaid
stateDiagram-v2
    direction TB

    state "草稿" as DRAFT
    state "待确认" as PENDING_CONFIRM
    state "已确认" as CONFIRMED
    state "已取消" as CANCELLED

    [*] --> DRAFT : 人工创建草稿
    [*] --> PENDING_CONFIRM : 来源采购订单或销售退货单审核生成
    DRAFT --> DRAFT : 修改草稿
    DRAFT --> PENDING_CONFIRM : 提交
    PENDING_CONFIRM --> PENDING_CONFIRM : 修改数量或备注
    PENDING_CONFIRM --> CONFIRMED : 仓库确认入库
    DRAFT --> CANCELLED : 取消手工草稿
    PENDING_CONFIRM --> CANCELLED : 取消手工或调整入库单，系统单随来源单取消
    CONFIRMED --> [*]
    CANCELLED --> [*]
```

## 状态含义与允许操作

| 状态 | 含义 | 允许操作 |
|---|---|---|
| DRAFT | 手工入库草稿，尚未提交，不增加库存 | 编辑、提交、取消 |
| PENDING_CONFIRM | 待仓库确认，可补录数量和质检数量，尚未增加库存 | 编辑备注/数量、确认入库、取消（系统来源生成的入库单需由来源单取消） |
| CONFIRMED | 已确认入库，已增加库存并生成流水，不可撤销 | 查询 |
| CANCELLED | 已取消，不增加库存 | 查询 |

## 状态转换条件

- 创建：系统关联的采购入库单由采购订单审核生成且状态直接为 PENDING_CONFIRM；销售退货入库由销售退货单审核生成且为 PENDING_CONFIRM；调整入库可人工创建为 DRAFT。
- 编辑：仅 DRAFT 和 PENDING_CONFIRM 可编辑并需版本号；DRAFT 可修改仓库、来源补录和明细；PENDING_CONFIRM 仅可修改备注和明细数量/质检数量，不允许增删明细或更换商品。
- 提交：仅 DRAFT 可提交为 PENDING_CONFIRM。
- 确认：仅 PENDING_CONFIRM 可确认，要求明细非空、版本一致；采购入库/销售退货入库校验来源剩余可确认数量。
- 取消：DRAFT/PENDING_CONFIRM 可取消；系统生成的采购入库单和销售退货入库单不得在仓储直接取消，必须通过来源单取消操作。

## 操作产生的业务影响

- 确认入库：按本次数量增加 warehouse_stock.stock_qty（库存行不存在时新建），写正数库存流水并记录前后数量、合格与不合格数量。
- 采购入库：回写采购订单明细 inbound_qty，推进 PARTIAL_INBOUND 或 INBOUND_DONE；未完成自动生成下一张剩余待确认入库单；完全入库刷新供应商平均到货周期。
- 销售退货入库：回写销售退货单 processed_qty，推进 PARTIAL_EXECUTED 或 COMPLETED；未完成自动生成下一张待确认入库单；不改变原销售订单。
- 质检数量要求：采购入库和销售退货入库合格加不合格等于本次数量；调整入库两者必须为 0。
- 合格与不合格数量不拆分库存余额，本次确认数量全部计入库存。取消不改变库存和流水。

## 相关模块及单据

- 仓储模块：入库单、入库明细、仓库库存余额、库存流水。
- 采购模块：采购订单、采购订单明细。
- 退货模块：销售退货单及明细。
- 基础资料：仓库、商品存在性校验。

## 异常情况和限制

- 不存在采购退货入库类型；不存在入库确认反审核、撤销确认、红冲、驳回或修改已确认入库单的接口。
- 入库确认只校验明细非空和来源剩余量，不校验本次确认数量必须大于 0；业务上应按实际到货数量填写后再确认。
- 当前智能体没有入库写入工具，只可通过只读查询了解数据，不能代替仓库执行入库确认或取消。
