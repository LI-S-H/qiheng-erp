---
knowledgeType: PROCESS
processCode: PURCHASE_ORDER
operationCode: ""
name: "采购订单流程"
aliases:
  - "采购订单"
  - "采购单"
  - "采购流程"
description: "采购订单从草稿创建、提交审核、审核通过、采购入库到入库完成或取消的完整流程，包含状态流转、入库回写规则、取消限制及关联入库单。"
---

# 采购订单流程

## 业务用途

采购订单用于向供应商采购商品并约定了预计到货、入库仓库和采购明细。采购订单从草稿到入库完成形成完整履约链路，审核通过后由仓库按生成的待确认入库单确认实际入库。

## 完整状态机

```mermaid
stateDiagram-v2
    direction TB

    state "草稿" as DRAFT
    state "已提交" as SUBMITTED
    state "已审核" as APPROVED
    state "部分入库" as PARTIAL_INBOUND
    state "入库完成" as INBOUND_DONE
    state "已取消" as CANCELLED

    [*] --> DRAFT : 创建采购订单
    DRAFT --> DRAFT : 修改草稿
    DRAFT --> SUBMITTED : 提交审核
    DRAFT --> CANCELLED : 取消订单
    SUBMITTED --> SUBMITTED : 修改订单
    SUBMITTED --> APPROVED : 审核通过
    SUBMITTED --> CANCELLED : 取消订单
    APPROVED --> CANCELLED : 未发生入库事实时取消
    APPROVED --> PARTIAL_INBOUND : 首次部分入库
    APPROVED --> INBOUND_DONE : 一次全部入库
    PARTIAL_INBOUND --> PARTIAL_INBOUND : 继续部分入库
    PARTIAL_INBOUND --> INBOUND_DONE : 剩余商品全部入库
    CANCELLED --> CANCELLED : 重复取消保持原状态
    INBOUND_DONE --> [*]
    CANCELLED --> [*]
```

## 状态含义与允许操作

| 状态 | 含义 | 允许操作 |
|---|---|---|
| DRAFT | 采购订单草稿，尚未提交 | 修改草稿、提交审核、取消 |
| SUBMITTED | 已提交，等待审核 | 修改订单、审核通过、取消 |
| APPROVED | 已审核，等待仓库入库 | 仓库确认采购入库、未发生入库事实时取消 |
| PARTIAL_INBOUND | 已发生部分入库，仍有剩余未入库数量 | 仓库继续确认剩余入库 |
| INBOUND_DONE | 全部数量已入库，流程结束 | 无后续状态转换 |
| CANCELLED | 订单已取消，流程结束 | 重复取消幂等保持原状态 |

## 状态转换条件

- 创建：生成 DRAFT，预计到货日期可空，但不能早于当天；供应商、仓库、商品需存在且启用，供货关系匹配且启用。
- 修改：仅 DRAFT 和 SUBMITTED 可修改且状态不变；SUBMITTED 修改时预计到货日期必填且不能早于当天。
- 提交：仅 DRAFT 可提交为 SUBMITTED；预计到货日期必填且不能早于当天，并重新校验业务明细。
- 审核：仅 SUBMITTED 可审核为 APPROVED；重新校验预计到货日期与明细，并生成待确认采购入库单。
- 入库回写：仅仓库确认采购入库单后，由系统将 APPROVED/PARTIAL_INBOUND 推进为 PARTIAL_INBOUND 或 INBOUND_DONE；部分入库自动生成下一张剩余数量待确认入库单。
- 取消：DRAFT、SUBMITTED 可取消；APPROVED 仅在未发生任何已确认入库事实时可取消，并作废关联未确认入库单；PARTIAL_INBOUND 和 INBOUND_DONE 不可取消。

## 操作产生的业务影响

- 审核通过：生成 PENDING_CONFIRM 的 PURCHASE_IN 入库单，等待仓库补录数量并确认；审核时冻结供应商推荐评分快照。
- 入库确认：仓库按本次数量增加库存并写库存流水，回写订单明细 inboundQty；全部入库后订单进入 INBOUND_DONE 并记录完全到货时间。
- 取消 APPROVED 订单：只作废未确认入库单，不会回退或修改已确认的库存与流水。
- 重复取消已取消订单：直接幂等返回，不产生第二次状态变化。

## 相关模块及单据

- 采购模块：采购订单、采购订单明细、审核生成采购入库单。
- 仓储模块：采购入库单、入库明细、仓库库存与库存流水。
- 供应商评分与趋势统计模块：审核冻结评分、完全入库刷新平均到货周期。
- 退货模块：已入库数量可作为采购退货来源。

## 异常情况和限制

- 已发生实际入库事实（存在已确认采购入库单）的采购订单不允许取消，不能通过取消撤销已完成入库。
- 后端不存在删除采购订单、反审核、驳回状态、直接入库 HTTP 接口。
- 重复提交或审核、状态不匹配、版本冲突、日期早于当天、明细为空或数量精度不合法都会被拒绝。
- 智能体当前只支持创建草稿、修改、提交和取消采购订单工具，不支持审核通过工具；实际写入仍以后端权限、状态、版本和事务校验为准。
