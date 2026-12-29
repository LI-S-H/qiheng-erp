---
knowledgeType: OPERATION
processCode: PURCHASE_ORDER
operationCode: "SUBMIT"
name: "提交采购订单"
aliases:
  - "提交采购订单审核"
  - "采购订单送审"
description: "将草稿采购订单提交审核的条件、预计到货日期要求、校验和状态影响，提交后进入 SUBMITTED。"
---

# 提交采购订单

## 操作目的

将草稿采购订单提交审核，进入等待审核状态。

## 允许状态

| 当前状态 | 是否允许 |
|---|---|
| 草稿 DRAFT | 允许，提交后为 SUBMITTED |
| 已提交及以上 | 不允许重复提交 |

## 操作前检查

- 确认用户具有 purchase:manage 权限。
- 确认订单存在且版本号一致。
- 确认预计到货日期必填，且不得早于当前日期。
- 复核供应商、仓库存在，明细非空、数量精度合法、供货关系匹配。

## 操作影响

- 采购订单状态由 DRAFT 变为 SUBMITTED，记录提交状态。
- 不生成入库单、不改变库存，仍需审核通过后才生成待确认入库单。

## 执行限制

- 日期为空、日期早于当天、明细非法或状态不匹配时提交失败。
- 智能体提交工具为 submit_purchase_order，需要人工确认。
