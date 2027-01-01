---
knowledgeType: PROCESS
processCode: STOCK_ADJUST
operationCode: ""
name: "库存调整流程"
aliases:
  - "库存调整"
  - "盘盈盘亏"
  - "调整入库"
  - "调整出库"
description: "库存调整通过调整入库单和调整出库单进行的流程、预占与确认规则，明确不支持独立盘点单、调拨单和直接改库存。"
---

# 库存调整流程

## 业务用途

库存调整用于记录非采购、非销售、非退货原因造成的库存增减，通过调整入库（ADJUST_IN）和调整出库（ADJUST_OUT）出入库单实现。ERP 不提供独立库存余额修改接口、盘点单或调拨单。

## 完整状态机

```mermaid
stateDiagram-v2
    direction TB

    state "草稿" as DRAFT
    state "待确认" as PENDING_CONFIRM
    state "已确认" as CONFIRMED
    state "已取消" as CANCELLED

    [*] --> DRAFT : 创建调整入库或调整出库草稿
    DRAFT --> DRAFT : 编辑草稿
    DRAFT --> PENDING_CONFIRM : 提交
    PENDING_CONFIRM --> PENDING_CONFIRM : 修改数量或备注
    PENDING_CONFIRM --> CONFIRMED : 确认调整出入库
    DRAFT --> CANCELLED : 取消并释放调整出库预占
    PENDING_CONFIRM --> CANCELLED : 取消并释放调整出库预占
    CONFIRMED --> [*]
    CANCELLED --> [*]
```

## 状态含义与允许操作

| 状态 | 含义 | 允许操作 |
|---|---|---|
| DRAFT | 调整草稿；调整出库草稿即预占 locked_qty | 编辑、提交、取消 |
| PENDING_CONFIRM | 待确认，尚未改变库存账面数量 | 修改数量/备注、确认、取消 |
| CONFIRMED | 已确认，库存已变动并生成流水，不可撤销 | 查询 |
| CANCELLED | 已取消；调整出库释放预占 | 查询 |

## 状态转换条件

- 创建：调整入库和调整出库均为人工创建 DRAFT，来源类型为 STOCK_ADJUST，不允许填写来源 ID/单号，系统生成 ADJ 前缀的来源单号，入库单号以 IB 开头，出库单号以 OB 开头。
- 编辑：仅 DRAFT/PENDING_CONFIRM 可编辑且需版本号；调整入库 DRAFT 可改仓库、原因和明细；PENDING_CONFIRM 仅可改备注和数量，不允许增删明细。
- 提交：DRAFT 提交为 PENDING_CONFIRM。
- 确认：PENDING_CONFIRM 且版本一致；出库要求本次数量大于 0、库存行存在且 stock_qty、locked_qty 均足够；入库确认增加库存，不合格/合格数量必须为 0。
- 取消：DRAFT/PENDING_CONFIRM 可取消；调整出库取消释放预占 locked_qty，调整入库取消不改变库存。

## 操作产生的业务影响

- 调整入库确认：增加库存 stock_qty，写正数库存流水。
- 调整出库确认：同时扣减 stock_qty 与 locked_qty，写负数库存流水；不得超出可用库存。
- 调整出库编辑或取消会按差额更新或释放 locked_qty。
- 所有确认后库存变动只能通过新的反向调整或正常业务单据处理，不能反审核或红冲。

## 相关模块及单据

- 仓储模块：入库单（ADJUST_IN）、出库单（ADJUST_OUT）、仓库库存余额、库存流水、库存余额查询接口。
- 调整原因字段：manual_reason 记录调整原因；不关联采购订单或销售订单。

## 异常情况和限制

- ERP 不支持盘点单、盘点明细、自动盘盈盘亏、调拨单、调拨自动配对、直接修改库存余额或历史库存重算。
- 盘点差异需人工分别创建调整入库（盘盈）或调整出库（盘亏）并填写原因；调拨需分别手工创建调出仓调整出库和调入仓调整入库，系统不校验两单对应关系。
- 当前智能体没有库存调整写入工具，只能只读查询库存和流水。
