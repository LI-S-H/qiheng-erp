---
knowledgeType: OPERATION
processCode: SALES_RETURN
operationCode: "CREATE"
name: "创建销售退货单"
aliases:
  - "申请销售退货"
  - "新建销售退货"
description: "创建销售退货草稿的来源资格、客户退货方向、仓库一致、可退量不受库存限制与权限要求。"
---

# 创建销售退货单

## 操作目的

为已出库的销售订单创建客户退货申请草稿。

## 允许状态

新单无当前状态，创建成功后进入 DRAFT。

## 操作前检查

- 确认当前用户具有销售创建权限 sales:create。
- 确认来源销售订单为 PARTIAL_OUTBOUND 或 OUTBOUND_DONE，明细已出库数量大于 0。
- 确认退货仓库等于来源销售订单仓库。
- 可退量为来源已出库数量减去其他有效退货单占用，不检查当前库存。
- 确认申请数量大于 0、精度合法、来源明细不重复，原因码和退货原因必填。

## 操作影响

- 生成 DRAFT 销售退货单，单号前缀 SR。
- 不占用来源可退额度、不锁定库存、不生成入库单。

## 执行限制

- 来源未出库、可退数量为 0 或仓库与来源单不一致时不能创建。
- 智能体申请工具为 prepare_return_order_draft（returnType=SALES_RETURN），需人工确认。
