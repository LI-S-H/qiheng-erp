---
knowledgeType: OPERATION
processCode: PURCHASE_RETURN
operationCode: "CREATE"
name: "创建采购退货单"
aliases:
  - "申请采购退货"
  - "新建采购退货"
description: "创建采购退货草稿的来源资格、仓库一致、可退量受库存限制、原因码与权限要求。"
---

# 创建采购退货单

## 操作目的

为已入库的采购订单创建采购退货申请草稿，准备后续提交和审核。

## 允许状态

新单无当前状态，创建成功后进入 DRAFT。

## 操作前检查

- 确认当前用户具有采购创建权限 purchase:create。
- 确认来源采购订单为 PARTIAL_INBOUND 或 INBOUND_DONE，且明细已入库数量大于 0。
- 确认退货仓库等于来源采购订单仓库。
- 计算可退数量：来源已入库数量减去其他有效退货单占用，并受当前仓库可用库存 stock_qty - locked_qty 限制。
- 确认申请数量大于 0、精度合法、来源明细不重复，处理方式和原因码有效，退货原因必填。

## 操作影响

- 生成 DRAFT 采购退货单，单号前缀 PR。
- 不占用来源可退额度、不锁定库存、不生成出库单。

## 执行限制

- 来源未入库或可退数量为 0、仓库库存可用不足、仓库与来源单不一致时不能创建。
- 智能体申请工具为 prepare_return_order_draft（returnType=PURCHASE_RETURN），需人工确认。
