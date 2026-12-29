---
knowledgeType: OPERATION
processCode: OUTBOUND
operationCode: "CREATE"
name: "创建出库单"
aliases:
  - "新建出库草稿"
  - "手工出库单"
  - "调整出库单"
description: "人工创建出库单草稿的类型、草稿预占库存、来源与明细规则及权限要求。"
---

# 创建出库单

## 操作目的

手工创建调整出库草稿，或由销售订单审核和采购退货单审核自动生成待确认出库单。

## 允许状态

新单无状态；手工创建后 DRAFT，来源单生成直接 PENDING_CONFIRM。

## 操作前检查

- 确认用户具有对应出库创建权限，仓库存在且启用。
- 确认出库类型属于 SALES_OUT、PURCHASE_RETURN 或 ADJUST_OUT。
- 调整出库不允许填写来源 ID/来源单号，需填写调整原因；人工补录来源需同时填写来源 ID 和单号。
- 明细商品存在，数量合法；调整出库创建草稿时校验可用库存并预占 locked_qty。

## 操作影响

- 生成 DRAFT 出库单或来源生成的 PENDING_CONFIRM 出库单，不扣减账面库存。
- ADJUST_OUT 草稿立即增加 locked_qty 预占；编辑按差额重算，取消释放。

## 执行限制

- 普通 SALES_OUT 与采购退货出库由来源单审核生成，不允许人工替代正常来源流程。
- 当前智能体没有出库创建工具。
