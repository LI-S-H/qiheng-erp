# 退货管理

[项目首页](../../../README.md) / [模块总览](../README.md) / 退货管理

## 模块概述

退货管理用一套统一的单据模型（`return_order` + `return_order_item`）承载采购退货和销售退货，通过 `return_type`（`PURCHASE_RETURN` / `SALES_RETURN`）区分方向。两种退货共用申请、审核、执行进度与状态机，但库存流动方向相反：

- **采购退货**：企业把货退给供应商 → 生成退货出库作业，仓库确认出库后减少库存。
- **销售退货**：客户把货退回企业 → 生成退货入库作业，仓库确认入库后增加库存。

## 原订单与可退数量计算

退货单必须关联原业务订单（采购订单或销售订单）、往来对象、仓库以及原订单明细（`source_item_id`），创建后来源订单、退货方向和仓库不可随意更改。

**可退数量的上限由原单实际履约量决定，而不是原单订购量**，并扣除其他有效退货单据已经占用的数量。对某条原单明细，可申请上限的口径为：

`可申请上限 = 原单已履约数量 − 其他有效退货单占用数量`

- 销售退货的已履约数量取原销售明细已确认出库量（已经发出去 60 件，客户最多只能退这 60 件，剩下未发货的 40 件只能走订单取消或减少履约，不能退货入库）。
- 采购退货还额外受**原仓可用库存**约束——即便订单历史收过 100 件，如果这 100 件已经发出去或被其他业务预占，当前仓库可用量不足以退回供应商时，同样会被拦截。
- 其他有效退货单占用包含已提交/审核/执行中的退货申请（草稿和已取消不计入有效占用）。编辑当前退货单查询可退数量时，**必须排除当前退货单自身的占用**，否则会把自己刚申请的额度误判为已被别人占用。

## 统一退货状态机

状态枚举：`DRAFT`、`SUBMITTED`、`APPROVED`、`PARTIAL_EXECUTED`、`COMPLETED`、`CANCELLED`。

```mermaid
stateDiagram-v2
    [*] --> DRAFT : 创建退货申请
    DRAFT --> SUBMITTED : 提交（复核可退量）
    SUBMITTED --> APPROVED : 审核（生成作业，采购退货预占）
    APPROVED --> PARTIAL_EXECUTED : 部分确认入/出库
    APPROVED --> COMPLETED : 全部确认入/出库
    PARTIAL_EXECUTED --> COMPLETED : 剩余数量执行完毕
    DRAFT --> CANCELLED : 取消
    SUBMITTED --> CANCELLED : 取消
    APPROVED --> CANCELLED : 无已执行量时取消
    COMPLETED --> [*]
    CANCELLED --> [*]
```

### 提交与审核

1. **提交（`submit`）**：
   - 权限按方向检查：采购退货需 `purchase:manage`，销售退货需 `sales:manage`（创建/编辑走 `purchase:create` / `sales:create` 方向的权限检查，见 Controller `checkPermission`）。
   - 已处于 `SUBMITTED` 的请求快速幂等直接返回。
   - 按**来源订单 ID** 加分布式锁，锁内重新加载退货单、校验 `DRAFT` 状态与乐观锁版本、预计执行日期非空且不早于当天，并**在锁内重新校验剩余可退数量**后更新状态。
2. **审核（`approve`）**：
   - 仅 `SUBMITTED` 可审核，同样先校验权限与版本，再按来源订单 ID 加锁并在锁内二次复核。
   - 逐条校验审核数量在 `0 ～ 申请数量` 之间且符合明细保存的数量精度快照，并且**至少一条明细审核数量大于 0**（全部不通过应走取消而不是全 0 审核）。
   - 再次复核可退数量后，生成对应的仓库作业单：采购退货生成退货出库作业并**预占仓库可用库存**；销售退货生成退货入库作业。退货执行数量后续由仓库确认回写。

### 删除

仅 `DRAFT` 草稿允许删除（需管理权限与乐观锁版本匹配），主表逻辑删除、明细物理删除。审核会真实生成仓库作业并影响库存预占，因此不提供“审核后直接删除”，也不对 AI 开放审核与删除工具。

## 分布式锁与防并发超退

这里有两把不同粒度、解决不同竞态的锁，理解这一点对排查并发问题很关键：

- **按原单 ID 加锁** `acquireSourceLock(sourceOrderId)`
  - 退货 `submit` 和 `approve`
  - **防止的问题**：两张针对同一原订单的退货单同时申请最后一批可退量。仅看页面读到的“可退 45 件”无法防并发，必须在锁内重算可退量
- **按退货单自身 ID 加来源操作锁** `sourceOperationLockSupport.acquire(sourceType, returnOrderId)`
  - `APPROVED` 状态取消、与仓库 `confirmBill` 确认互斥
  - **防止的问题**：取消释放库存预占的同时仓库正在确认出库/入库，避免同一批货既被释放又被确认

`SourceOperationLockSupport` 要求在数据库事务内获取 Redisson 锁（`tryLock(5s)`），并在事务完成后（`afterCompletion`）统一释放，避免事务未提交锁先释放造成的脏读。

## 取消、库存释放与边界

- **允许取消的状态**：`DRAFT`、`SUBMITTED`，以及**没有任何已执行数量**（`processed_qty` 全为 0）的 `APPROVED`。
- **明确不可取消的状态**：`PARTIAL_EXECUTED`（已部分执行）、`COMPLETED`、`CANCELLED` 会直接抛出状态异常；`APPROVED` 下只要任一条明细已有 `processedQty > 0` 也拒绝取消。
- **取消时的资源处理**：
  - `DRAFT` / `SUBMITTED` 尚未生成确认中的作业单，直接更新状态为 `CANCELLED`（此后其他退货单重算可退量时不再把它计入占用）。
  - `APPROVED` 在退货单操作锁保护下：取消关联的待确认仓库作业单（`CANCELLED`），释放采购退货预占的 `locked_qty`，再更新退货单状态。若关联作业已被仓库确认，则取消失败回滚。
- **部分执行后的退货**：剩余未执行部分不能通过简单取消清空，若客户或供应商不再退剩余部分，应结合业务侧实际已入出库记录处理；已发生实物出入库的差额通过新的单据或调整流程闭环，保留完整流水。

## 两个并发申请的手算示例

假设原销售明细订购 100 件，已确认出库 **60 件**，另有退货单 A 已审核占用 **15 件**，则当前剩余可退上限为 `60 - 15 = 45` 件。

操作员甲和操作员乙同时提交两张退货申请，每张申请 **30 件**：

1. 两张单都在 `submit` 时按同一个 `sourceOrderId` 竞争 Redisson 锁。
2. 甲先拿到锁，在锁内查到已占用 15 件、本次 30 件 ≤ 剩余 45 件，提交成功并提交数据库事务，然后释放锁。
3. 乙随后拿到锁，**重新查询**已占用量变为 `15 + 30 = 45` 件，剩余可退上限降为 `60 - 45 = 15` 件。乙申请 30 件 > 15 件，触发可退数量校验失败并回滚，不会超退。

## 实现参考

- 退货核心服务：`erp-server/erp-return/src/main/java/com/qiheng/erp/returnorder/service/impl/ReturnOrderServiceImpl.java`
- 状态枚举与来源锁：`domain/enums/ReturnStatus.java`、`erp-warehouse/.../service/support/SourceOperationLockSupport.java`
- 可退量来源接口：`erp-purchase/.../PurchaseReturnSourceProvider.java`、`erp-sales/.../SalesReturnSourceProvider.java`
