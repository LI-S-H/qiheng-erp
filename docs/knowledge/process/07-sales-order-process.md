---
knowledgeType: PROCESS
processCode: SALES_ORDER
operationCode: ""
name: "销售订单流程"
aliases:
  - "销售订单"
  - "销售单"
  - "销售流程"
description: "销售订单从草稿创建、提交锁定库存、审核生成出库单、仓库出库到全部出库完成或取消的完整流程和状态流转规则。"
---

# 销售订单流程

## 业务用途

销售订单用于向客户销售商品，提交时锁定仓库可用库存，审核通过后生成待确认销售出库单，由仓库确认实际出库并回写订单出库进度。

## 完整状态机

```mermaid
stateDiagram-v2
    direction TB

    state "草稿" as DRAFT
    state "已提交" as SUBMITTED
    state "已审核" as APPROVED
    state "部分出库" as PARTIAL_OUTBOUND
    state "全部出库" as OUTBOUND_DONE
    state "已取消" as CANCELLED

    [*] --> DRAFT : 创建销售订单
    DRAFT --> DRAFT : 修改草稿
    DRAFT --> SUBMITTED : 提交并锁定库存
    DRAFT --> CANCELLED : 取消订单
    SUBMITTED --> SUBMITTED : 修改订单并重算锁定
    SUBMITTED --> APPROVED : 审核通过
    SUBMITTED --> CANCELLED : 取消并释放锁定
    APPROVED --> CANCELLED : 未发生出库时取消并释放锁定
    APPROVED --> PARTIAL_OUTBOUND : 首次部分出库
    APPROVED --> OUTBOUND_DONE : 一次全部出库
    PARTIAL_OUTBOUND --> PARTIAL_OUTBOUND : 继续部分出库
    PARTIAL_OUTBOUND --> OUTBOUND_DONE : 剩余商品全部出库
    CANCELLED --> CANCELLED : 重复取消保持原状态
    OUTBOUND_DONE --> [*]
    CANCELLED --> [*]
```

## 状态含义与允许操作

| 状态 | 含义 | 允许操作 |
|---|---|---|
| DRAFT | 销售订单草稿，不占库存 | 修改草稿、提交、取消 |
| SUBMITTED | 已提交，仓库库存已按订单数量锁定 | 修改并重算锁定、审核通过、取消并释放锁定 |
| APPROVED | 已审核，等待仓库出库 | 仓库确认销售出库、未发生出库时取消并释放锁定 |
| PARTIAL_OUTBOUND | 已发生部分出库，仍有剩余数量未出库 | 仓库继续确认剩余出库 |
| OUTBOUND_DONE | 全部出库完成，流程结束 | 无后续状态转换 |
| CANCELLED | 订单已取消，流程结束 | 重复取消幂等保持原状态 |

## 状态转换条件

- 创建：生成 DRAFT；客户、仓库、商品需存在且启用；同一商品不能重复；预计发货日期可为空。
- 修改：DRAFT、SUBMITTED 可修改且状态不变；SUBMITTED 预计发货日期必填且不得早于当天，禁止修改仓库，并按数量差值重新计算 locked_qty。
- 提交：仅 DRAFT 可提交；预计发货日期必填且不得早于当天；按产品加行锁校验可用库存 stock_qty - locked_qty，成功后将订单数量写入 locked_qty。
- 审核：仅 SUBMITTED 可审核；校验明细 locked_qty 与订单数量一致，并生成待确认销售出库单。
- 出库回写：仓库确认销售出库后，系统累加明细 outbound_qty，推进 PARTIAL_OUTBOUND 或 OUTBOUND_DONE；未全部出库自动生成下一张待确认出库单。
- 取消：DRAFT 不占库存可直接取消；SUBMITTED 取消释放 locked_qty；APPROVED 仅无已确认出库单时可取消，同时作废未确认出库单并释放锁定；PARTIAL_OUTBOUND 和 OUTBOUND_DONE 不可取消。

## 操作产生的业务影响

- 提交锁定库存：增加 warehouse_stock.locked_qty，可用库存相应减少；不生成出库单。
- 审核通过：生成 PENDING_CONFIRM 的 SALES_OUT 出库单，发布销售看板和 TOP 商品排行统计事件。
- 出库确认：仓库扣减库存余额 stock_qty 与 locked_qty，写负数库存流水，并回写订单出库进度。
- 取消 APPROVED：只作废待确认出库单并释放锁定，不回退已确认的库存和流水。

## 相关模块及单据

- 销售模块：销售订单、销售订单明细、客户资料、销售退货来源。
- 仓储模块：待确认销售出库单、仓库库存预占、出库流水。
- 统计排行模块：销售趋势与 TOP 商品排行。
- 退货模块：已出库数量可作为销售退货可退来源。

## 异常情况和限制

- 可用库存不足、锁定数量异常、缺少库存记录时提交或审核失败。
- 已出库（存在已确认销售出库单）的订单不允许取消。
- 后端不存在删除销售订单、反审核、驳回状态和直接出库 HTTP 接口。
- 前端只对 DRAFT/SUBMITTED 展示取消入口，虽然后端允许取消未出库的 APPROVED 订单；智能体工具仅支持创建草稿、修改、提交和取消，不支持审核通过工具。
