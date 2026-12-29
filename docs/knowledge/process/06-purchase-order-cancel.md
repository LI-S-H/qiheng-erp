---
knowledgeType: OPERATION
processCode: PURCHASE_ORDER
operationCode: "CANCEL"
name: "取消采购订单"
aliases:
  - "采购订单取消"
  - "作废采购订单"
description: "取消采购订单允许状态、入库事实限制、作废未确认入库单、权限及业务影响，部分入库或入库完成后不允许取消。"
---

# 取消采购订单

## 操作目的

终止尚未完成且满足取消条件的采购订单。

## 允许状态

| 当前状态 | 是否允许 |
|---|---|
| 草稿 DRAFT | 允许 |
| 已提交 SUBMITTED | 允许 |
| 已审核 APPROVED 且未发生入库事实 | 允许 |
| 部分入库 PARTIAL_INBOUND | 不允许 |
| 入库完成 INBOUND_DONE | 不允许 |
| 已取消 CANCELLED | 幂等保持原状态 |

## 操作前检查

- 确认采购订单存在，用户具有 purchase:create 权限（后端取消采购订单接口使用 purchase:create；智能体 cancel_purchase_order 工具权限校验要求 purchase:manage，实际执行仍以后端权限校验为准）。
- 确认订单版本号与当前数据一致。
- 检查订单是否已存在已确认的采购入库单（实际入库事实）。
- 已审核订单检查并处理关联的未确认入库工作单。

## 操作影响

- 未取消订单状态变为 CANCELLED，记录取消。
- 已审核订单取消时同步作废关联的未确认采购入库单。
- 不修改库存余额和历史库存流水，不删除采购订单。

## 执行限制

- 只要已确认采购入库，就不能取消订单，也不能通过取消撤销已完成入库。
- 部分入库或入库完成的订单不可取消；后续处理应使用退货等实际支持流程。
- 智能体取消工具为 cancel_purchase_order，需要人工确认；不存在删除订单或反审核操作。
