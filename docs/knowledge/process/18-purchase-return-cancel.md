---
knowledgeType: OPERATION
processCode: PURCHASE_RETURN
operationCode: "CANCEL"
name: "取消采购退货单"
aliases:
  - "撤销采购退货"
  - "采购退货取消"
description: "取消采购退货单的允许状态、原因必填、作废出库单、释放锁定库存与已执行不可取消限制。"
---

# 取消采购退货单

## 操作目的

终止尚未执行的采购退货单，并释放其占用的来源可退额度和锁定库存。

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

- 确认用户具有 purchase:manage 权限，退货单存在且当前状态允许取消。
- 提交取消原因，原因必填且长度不超过 500 字。
- 已审核状态检查关联出库单均未确认执行，且明细 processed_qty 均为 0。

## 操作影响

- 状态变为 CANCELLED，记录取消原因。
- DRAFT/SUBMITTED 取消释放来源可退额度占用，不涉及库存锁定。
- APPROVED 取消先作废关联待确认出库单，再按审核数量减已执行数量释放 locked_qty。
- 不修改已确认库存和库存流水。

## 执行限制

- 已部分执行或已完成、已取消的采购退货单不可取消。
- 取消操作非幂等，重复取消会按状态不允许处理。
- 智能体取消工具为 cancel_return_order，需人工确认。
