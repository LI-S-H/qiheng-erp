---
knowledgeType: OPERATION
processCode: SALES_RETURN
operationCode: "SUBMIT"
name: "提交销售退货单"
aliases:
  - "销售退货送审"
  - "提交销售退货申请"
description: "提交销售退货草稿的日期校验、来源可退量复核、状态转换和权限。"
---

# 提交销售退货单

## 操作目的

将销售退货草稿提交审核，开始占用来源销售订单可退额度。

## 允许状态

| 当前状态 | 是否允许 |
|---|---|
| 草稿 DRAFT | 允许，提交后为 SUBMITTED |
| 已提交 SUBMITTED | 幂等返回成功 |
| 其他状态 | 不允许 |

## 操作前检查

- 确认用户具有 sales:manage 权限，退货单存在且版本号一致。
- 确认预计执行日期必填且不得早于当前日期。
- 按来源销售订单加锁重新校验可退数量。

## 操作影响

- 状态变为 SUBMITTED，按申请数量占用来源可退额度。
- 不锁定库存、不生成入库单。

## 执行限制

- 日期不合法或可退量超限时提交失败。
- 智能体提交工具为 submit_return_order，需人工确认。
