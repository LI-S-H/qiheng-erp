---
knowledgeType: OPERATION
processCode: STOCK_ADJUST
operationCode: "CANCEL"
name: "取消库存调整单"
aliases:
  - "调整单取消"
  - "取消调整出库"
description: "取消未确认库存调整单的状态要求、调整出库释放锁定预占及库存不变化的说明。"
---

# 取消库存调整单

## 操作目的

取消尚未确认的库存调整入库或出库单。

## 允许状态

| 当前状态 | 是否允许 |
|---|---|
| 草稿 DRAFT | 允许，取消后为 CANCELLED |
| 待确认 PENDING_CONFIRM | 允许，取消后为 CANCELLED |
| 已确认 CONFIRMED | 不允许 |
| 已取消 CANCELLED | 不允许重复取消 |

## 操作前检查

- 确认用户具有仓储操作权限，调整单版本一致且尚未确认。
- 调整出库单检查预占锁定数量，确认取消原因说明。

## 操作影响

- 状态变为 CANCELLED。
- 调整出库取消释放 locked_qty，可用库存恢复；调整入库取消不改变库存。
- 不生成库存流水，不改变已确认库存。

## 执行限制

- 已确认调整单不能取消；重复取消不允许。
- 当前智能体没有库存调整取消工具。
