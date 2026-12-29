---
knowledgeType: OPERATION
processCode: SALES_RETURN
operationCode: "CANCEL"
name: "取消销售退货单"
aliases:
  - "撤销销售退货"
  - "销售退货取消"
description: "取消销售退货单的允许状态、原因必填、作废入库单且不涉及库存释放、已执行不可取消限制。"
---

# 取消销售退货单

## 操作目的

终止尚未执行的销售退货单，作废未确认的退货入库工作单并释放来源可退额度占用。

## 允许状态

| 当前状态 | 是否允许 |
|---|---|
| 草稿 DRAFT | 允许 |
| 已提交 SUBMITTED | 允许 |
| 已审核 APPROVED 且所有明细未执行 | 允许 |
| 部分执行 PARTIAL_EXECUTED | 不允许 |
| 已完成 COMPLETED | 不允许 |
| 已取消 CANCELLED | 不允许重复取消 |

## 操作前检查

- 确认用户具有 sales:manage 权限，退货单状态允许取消。
- 提交取消原因且不超过 500 字。
- 已审核状态检查关联入库单均未确认，且明细 processed_qty 均为 0。

## 操作影响

- 状态变为 CANCELLED，记录取消原因。
- DRAFT/SUBMITTED 取消释放来源可退额度占用。
- APPROVED 取消作废关联待确认入库单；销售退货审核未预占库存，因此不释放锁定库存。
- 发布趋势与 TOP 排行恢复事件。

## 执行限制

- 已部分执行或已完成、已取消的销售退货单不可取消。
- 取消操作非幂等；智能体取消工具为 cancel_return_order，需人工确认。
