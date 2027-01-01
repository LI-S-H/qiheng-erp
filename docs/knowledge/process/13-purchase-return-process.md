---
knowledgeType: PROCESS
processCode: PURCHASE_RETURN
operationCode: ""
name: "采购退货流程"
aliases:
  - "采购退货"
  - "退回供应商"
  - "采购退货单"
description: "采购退货从草稿申请、提交占用可退额度、审核通过生成退货出库单并预占锁定库存、仓库出库到部分执行或完成、取消限制的完整流程。"
---

# 采购退货流程

## 业务用途

采购退货用于将已入库的采购商品退回供应商。退货方向为采购退货（PURCHASE_RETURN），货物流向是仓库出库，审核通过后生成待确认采购退货出库单并预占库存。

## 完整状态机

```mermaid
stateDiagram-v2
    direction TB

    state "草稿" as DRAFT
    state "已提交" as SUBMITTED
    state "已审核" as APPROVED
    state "部分执行" as PARTIAL_EXECUTED
    state "已完成" as COMPLETED
    state "已取消" as CANCELLED

    [*] --> DRAFT : 创建采购退货单
    DRAFT --> DRAFT : 修改草稿
    DRAFT --> [*] : 删除草稿及明细
    DRAFT --> SUBMITTED : 提交
    DRAFT --> CANCELLED : 取消
    SUBMITTED --> SUBMITTED : 修改申请
    SUBMITTED --> APPROVED : 审核通过
    SUBMITTED --> CANCELLED : 取消
    APPROVED --> CANCELLED : 未执行时取消并释放库存
    APPROVED --> PARTIAL_EXECUTED : 仓库部分退货出库
    APPROVED --> COMPLETED : 一次全部退货出库
    PARTIAL_EXECUTED --> PARTIAL_EXECUTED : 继续退货出库
    PARTIAL_EXECUTED --> COMPLETED : 剩余数量全部出库
    COMPLETED --> [*]
    CANCELLED --> [*]
```

## 状态含义与允许操作

| 状态 | 含义 | 允许操作 |
|---|---|---|
| DRAFT | 采购退货草稿，不占用来源可退额度，不锁库存 | 修改、提交、取消、删除 |
| SUBMITTED | 已提交待审核，按申请数量占用来源可退额度，不锁库存 | 修改、审核、取消 |
| APPROVED | 已审核，按审核数量占用额度并锁定库存，生成待确认出库单 | 仓库确认退货出库；未执行时可取消 |
| PARTIAL_EXECUTED | 已部分出库，剩余数量生成下一张待确认出库单 | 仓库继续确认剩余出库 |
| COMPLETED | 审核数量全部出库完成，流程结束 | 无后续状态转换 |
| CANCELLED | 已取消，流程结束 | 无 |

## 状态转换条件

- 来源资格：仅 PARTIAL_INBOUND 或 INBOUND_DONE 的采购订单可退货，且仅已入库数量大于 0 的明细可选。
- 创建：DRAFT；退货仓库必须等于原采购订单仓库；申请数量大于 0 且不超过可退量；处理方式、原因码和原因必填。
- 可退量：min(来源已入库数量 - 其他有效退货单占用, 仓库可用库存 stock_qty - locked_qty)。
- 提交：仅 DRAFT 可提交；预计执行日期必填且不得早于当天；按来源订单锁重新校验可退量；已提交重复提交幂等成功。
- 审核：仅 SUBMITTED 可审核；逐明细审核数量在 0 与申请量之间，至少一条大于 0；全部为 0 不能审核通过，应取消。
- 出库执行：仅仓库确认采购退货出库单后，累加退货明细 processed_qty，推进 PARTIAL_EXECUTED 或 COMPLETED，并为未完成数量生成下一张待确认出库单。
- 取消：DRAFT、SUBMITTED 可取消；APPROVED 且所有明细未执行时可取消并释放锁定库存；PARTIAL_EXECUTED 和 COMPLETED 不可取消。

## 操作产生的业务影响

- 提交：SUBMITTED 按申请数量占用来源可退额度，不锁库存。
- 审核通过：写入审核数量、审核人和时间；生成 PENDING_CONFIRM 采购退货出库单（PURCHASE_RETURN），按待处理数量增加 warehouse_stock.locked_qty；发布趋势失效事件。
- 仓库确认出库：扣减库存余额 stock_qty 与 locked_qty，写负数库存流水，回写退货进度和下一张工作单；不回写采购订单入库数量或订单状态。
- 取消 APPROVED：作废未确认出库单，按审核数量减已执行数量释放 locked_qty；不改动已确认的库存与流水。
- 审核完成后采购订单保留原入库事实；订单详情通过退货覆盖度展示退货情况。

## 相关模块及单据

- 采购模块：采购订单、已入库采购明细。
- 退货模块：采购退货单、退货明细、退货审核记录。
- 仓储模块：采购退货出库单、仓库库存锁定、出库库存流水。

## 异常情况和限制

- 当前仓库可用库存不足、来源可退量不足、精度超出来源明细精度时创建或提交失败。
- 审核后不能修改数量、撤回提交、重新审核；部分执行和完成状态不可取消。
- 不存在采购退货入库单、退款或换货执行状态；handlingType 仅为记录字段，不驱动退款动作。
- 智能体支持创建/修改/提交/取消采购退货单及 query_returnable_items 查询；不支持退货审核、删除和仓储出库确认工具。
