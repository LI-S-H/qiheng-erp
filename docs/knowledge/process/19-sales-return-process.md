---
knowledgeType: PROCESS
processCode: SALES_RETURN
operationCode: ""
name: "销售退货流程"
aliases:
  - "销售退货"
  - "客户退货"
  - "销售退货单"
description: "销售退货从草稿申请、提交占用来源可退额度、审核通过生成待确认入库单但不预占库存、仓库确认退货入库到完成或取消的完整流程。"
---

# 销售退货流程

## 业务用途

销售退货用于接收客户退回的已销售商品。退货方向为销售退货（SALES_RETURN），货物流向是退货入库，审核通过后生成待确认销售退货入库单，不预占库存，仓库确认入库后增加库存。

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

    [*] --> DRAFT : 创建销售退货单
    DRAFT --> DRAFT : 修改草稿
    DRAFT --> [*] : 删除草稿及明细
    DRAFT --> SUBMITTED : 提交
    DRAFT --> CANCELLED : 取消
    SUBMITTED --> SUBMITTED : 修改申请
    SUBMITTED --> APPROVED : 审核通过
    SUBMITTED --> CANCELLED : 取消
    APPROVED --> CANCELLED : 未执行时取消并作废入库单
    APPROVED --> PARTIAL_EXECUTED : 仓库部分入库
    APPROVED --> COMPLETED : 一次全部入库
    PARTIAL_EXECUTED --> PARTIAL_EXECUTED : 继续退货入库
    PARTIAL_EXECUTED --> COMPLETED : 剩余数量全部入库
    COMPLETED --> [*]
    CANCELLED --> [*]
```

## 状态含义与允许操作

| 状态 | 含义 | 允许操作 |
|---|---|---|
| DRAFT | 销售退货草稿，不占用来源可退额度 | 修改、提交、取消、删除 |
| SUBMITTED | 已提交待审核，按申请数量占用来源可退额度 | 修改、审核、取消 |
| APPROVED | 已审核，按审核数量占用额度，生成待确认入库单，不锁库存 | 仓库确认销售退货入库；未执行时可取消 |
| PARTIAL_EXECUTED | 已部分入库，剩余数量生成下一张待确认入库单 | 仓库继续确认剩余入库 |
| COMPLETED | 审核数量全部入库完成，流程结束 | 无后续状态转换 |
| CANCELLED | 已取消，流程结束 | 无 |

## 状态转换条件

- 来源资格：仅 PARTIAL_OUTBOUND 或 OUTBOUND_DONE 的销售订单可退货，且仅已出库数量大于 0 的明细可选。
- 创建：DRAFT；退货仓库必须等于原销售订单仓库；申请数量大于 0 且不超过可退量；原因码和原因必填。
- 可退量：max(0, 来源已出库数量 - 其他有效退货单占用)，销售退货不受当前仓库库存限制。
- 提交：仅 DRAFT 可提交；预计执行日期必填且不得早于当天；按来源订单锁重新校验可退量；重复提交幂等成功。
- 审核：仅 SUBMITTED 可审核；审核数量在 0 和申请量之间且至少一条大于 0；全部为 0 应取消。
- 入库执行：仅仓库确认销售退货入库单后，累加退货明细 processed_qty，推进 PARTIAL_EXECUTED 或 COMPLETED，并为未完成数量生成下一张待确认入库单。
- 取消：DRAFT、SUBMITTED 可取消；APPROVED 且所有明细未执行时可取消并作废待确认入库单；PARTIAL_EXECUTED 和 COMPLETED 不可取消。

## 操作产生的业务影响

- 提交：SUBMITTED 按申请数量占用来源可退额度，不锁库存。
- 审核通过：写入审核数量和审核信息；生成 PENDING_CONFIRM 销售退货入库单（SALES_RETURN），不预占库存、不增加库存；发布销售退货趋势与 TOP 排行反向调整事件。
- 仓库确认入库：增加仓库库存 stock_qty 并写正数库存流水，回写退货进度和下一张入库单；不改变原销售订单出库数量和状态。
- 取消 APPROVED：只取消待确认入库单，不释放库存锁定（审核未预占），同时调整趋势与排行。
- 退货完成后原销售订单保留出库事实，订单详情附加退货覆盖度。

## 相关模块及单据

- 销售模块：销售订单、已出库销售明细。
- 退货模块：销售退货单、退货明细、审核记录。
- 仓储模块：销售退货入库单、入库确认、库存增加和入库流水。

## 异常情况和限制

- 来源订单未出库或可退量不足时无法创建或提交；审核后不能修改数量或撤回提交。
- 不存在销售退货出库单、退款执行状态；handlingType 仅记录处理方式，不驱动退款或换货。
- 智能体支持创建/修改/提交/取消销售退货单及 query_returnable_items；不支持退货审核、删除和仓储入库确认工具。
