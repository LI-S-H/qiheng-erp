---
knowledgeType: OPERATION
processCode: SALES_ORDER
operationCode: "UPDATE"
name: "修改销售订单"
aliases:
  - "编辑销售单"
  - "修改销售草稿"
description: "修改销售订单草稿或已提交订单的规则，已提交修改会重算库存锁定且禁止更换仓库。"
---

# 修改销售订单

## 操作目的

在订单审核前修改销售订单的客户、仓库、预计发货日期或商品明细。

## 允许状态

| 当前状态 | 是否允许 |
|---|---|
| 草稿 DRAFT | 允许，状态不变 |
| 已提交 SUBMITTED | 允许，状态不变 |
| 已审核及之后 | 不允许 |

## 操作前检查

- 确认用户具有 sales:manage 权限，订单存在且版本号一致。
- DRAFT 可更换仓库；SUBMITTED 禁止修改仓库，预计发货日期必填且不得早于当天。
- SUBMITTED 修改需按新旧数量差值先释放再预占库存并校验可用库存。
- 重新校验客户、仓库、商品启用状态和明细精度。

## 操作影响

- 全量替换销售订单明细。
- SUBMITTED 状态下修改数量会实时调整 warehouse_stock.locked_qty，保持明细 locked_qty 与新数量一致。
- 草稿修改不占用库存，已提交修改后仍保持 SUBMITTED。

## 执行限制

- 已审核、部分出库、全部出库和已取消订单不可修改。
- 已提交状态修改若库存不足会失败并回滚锁定变更。
- 智能体修改工具为 update_sales_order_draft，需人工确认。
