# 采购管理

[项目首页](../../../README.md) / [模块总览](../README.md) / 采购管理

## 模块概述

采购管理覆盖供应商档案、供货关系（报价）、采购订单全生命周期以及供应商评分。它与仓储模块分工明确：**采购服务负责“买什么、向谁买、什么价格买”和履约进度，仓库作业负责“实际收到了多少、质检是否合格”**。

## 子模块

- [供应商评分](supplier-scoring.md)：价格、交付、质量、服务四维评分模型，以及 5 分钟合并、RocketMQ 延迟重算与定时校正

## 供应商与供货关系

`supplier_product` 连接供应商与商品，一条记录代表“某供应商对某商品的供货能力”，包含报价（`quoted_purchase_price`）、报价有效期（`quote_valid_until`）、启停状态、累计入库计价金额（`score_basis_amount`）及评分字段。

采购选品时的推荐分与供应商列表上的综合分不是同一个字段，聚合粒度不同，区别见[供应商评分](supplier-scoring.md#供货推荐分与供应商综合分)。

## 采购订单生命周期

订单状态枚举为 `DRAFT`、`SUBMITTED`、`APPROVED`、`PARTIAL_INBOUND`、`INBOUND_DONE`、`CANCELLED`：

```mermaid
stateDiagram-v2
    [*] --> DRAFT : 创建草稿
    DRAFT --> SUBMITTED : 提交
    SUBMITTED --> APPROVED : 审核（生成待入库作业）
    APPROVED --> PARTIAL_INBOUND : 首批确认入库
    APPROVED --> INBOUND_DONE : 一次全部确认入库
    PARTIAL_INBOUND --> INBOUND_DONE : 全部确认入库
    DRAFT --> CANCELLED : 取消
    SUBMITTED --> CANCELLED : 取消
    APPROVED --> CANCELLED : 无入库事实时取消
    INBOUND_DONE --> [*]
    CANCELLED --> [*]
```

### 各阶段动作与约束

1. **创建与编辑**：创建草稿需 `purchase:create`，编辑需 `purchase:create` 或 `purchase:manage`（`checkPermissionOr`）。仅 `DRAFT` 和 `SUBMITTED` 可编辑，`SUBMITTED` 编辑时预计到货日期必填；明细采用全量替换（此阶段 `inboundQty` 必为 0）。明细保存交易时的商品与数量精度快照；供货关系不属于所选供应商/商品时拒绝保存。注意：采购订单没有独立的“撤回草稿”接口，已提交订单修改后直接重新走提交/审核。
2. **提交**：需 `purchase:manage`，进入 `SUBMITTED` 前复核供应商、仓库、供货关系有效性及明细数量。
3. **审核**：需 `purchase:manage`，`SUBMITTED → APPROVED`，在**同一数据库事务**内生成待确认采购入库作业单（`PENDING_CONFIRM`），单据与仓库建立关联，但此时库存余额尚未增加。
4. **分批入库与回写**：仓管确认一批入库时，仓库模块校验来源明细、本次实收与合格/不合格数量，更新库存余额并写入库存流水，再通过 `PurchaseInboundWritebackPort` 在事务内累计采购明细的 `inbound_qty`、累加 `score_basis_amount`（计价基数），并回写采购单状态为 `PARTIAL_INBOUND` 或 `INBOUND_DONE`。订单状态更新带乐观锁版本校验，冲突时提示刷新重试。

## 取消条件与并发控制

- **可取消状态**：接口权限为 `purchase:create`，仅允许 `DRAFT`、`SUBMITTED` 以及 `APPROVED` 状态取消。已处于 `CANCELLED` 的请求幂等直接返回。已审核取消会在同一事务内先确认无入库事实，再作废全部关联的未确认入库作业单，避免留下孤儿作业继续收货。
- **不可取消路径**：只要确认过任意一批入库（`PARTIAL_INBOUND` 或 `INBOUND_DONE`），就不允许直接取消原采购单；后续货物退回必须走[退货管理](../returns/README.md)，通过逆向出库保留原始流水。
- **并发控制**：
  - 仓库确认与采购取消竞争同一入库单时，由仓库作业状态和版本校验保证互斥，一方成功后另一方重读状态失败退出。
  - 单据编辑、审核和回写统一使用乐观锁 `version` 检查，防止旧页面覆盖新进度。
  - 回写平均到货周期、累加 `score_basis_amount` 与评分重算时按固定顺序获取供应商行锁（先锁 `supplier` 主表行），降低与夜间校正任务交叉加锁的死锁风险。

## 履约完成后的两条下游路径

- **质量与退货**：入库单记录每批合格与不合格数量；若后续需要将货物退回供应商，关联原采购单及明细创建采购退货。可退数量与原单履约量挂钩。
- **供应商评分**：订单推进到 `INBOUND_DONE` 后，在事务提交后（`afterCommit`）触发按供应商合并的延迟评分；部分入库不触发即时评分消息，由每日校正任务兜底。详见[供应商评分](supplier-scoring.md)。

## 实现参考

- 采购订单服务与状态：`erp-server/erp-purchase/src/main/java/com/qiheng/erp/purchase/service/impl/PurchaseOrderServiceImpl.java`、`domain/purchaseorder/enums/PurchaseOrderStatus.java`
- 采购入库回写适配器：`erp-server/erp-purchase/src/main/java/com/qiheng/erp/purchase/service/support/PurchaseInboundWritebackPort.java`
- 入库作业服务：`erp-server/erp-warehouse/src/main/java/com/qiheng/erp/warehouse/service/impl/InboundBillServiceImpl.java`
