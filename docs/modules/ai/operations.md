# 业务工具与人工确认

[项目首页](../../../README.md) / [模块总览](../README.md) / [AI 智能体](README.md) / 业务工具与人工确认

## 模块概述

AI 智能体可以直接参与业务流转，但不能让模型“说完一句话就把数据库改了”。业务工具层把写操作设计成**参数声明 → 权限预检 → 流程规则门禁 → 图级人工确认（HITL）→ 业务服务执行 → 回执恢复**的闭环。

AI 写操作与 ERP 页面操作最终落到同一套业务 Service，不另开绕过状态机的后门。同时，**AI 不提供单据审核（approve）和删除（delete）工具**——审核会生成仓库作业并直接影响库存，必须由人在业务管理页面完成。

## 工具清单与分组

- **采购单**
  - **创建草稿**：`prepare_purchase_order_draft`
  - **修改草稿/待审核单**：`update_purchase_order_draft`
  - **提交审核**：`submit_purchase_order`
  - **取消**：`cancel_purchase_order`
- **销售单**
  - **创建草稿**：`prepare_sales_order_draft`
  - **修改草稿/待审核单**：`update_sales_order_draft`
  - **提交审核**：`submit_sales_order`
  - **取消**：`cancel_sales_order`
- **退货单（采购/销售统一）**
  - **创建草稿**：`prepare_return_order_draft`
  - **修改草稿/待审核单**：`update_return_order_draft`
  - **提交审核**：`submit_return_order`
  - **取消**：`cancel_return_order`
  - **只读辅助**：`query_returnable_items`（查来源单剩余可退数量）

上述 12 个写工具和追问工具 `ask_user` 都注册在 `HumanInTheLoopHook` 的 `approvalOn` 列表中，加上 `ask_user` 共 13 个图级中断工具。

工具类的 `@Tool` 方法本身**只声明参数结构，正常路径下不会执行写库方法体**——模型发起工具调用后，图在进入工具节点前被 `HumanInTheLoopHook` 拦截，把控制权交还给用户和外部接口。

## 执行前的三道门禁

在生成确认卡片（或执行确认动作）之前，模型调用必须经过三道检查：

### 1. 权限预检（`OrderToolPermissionHook`）

Hook 在 HITL 之前根据工具绑定检查当前登录用户的实时权限码：

`OrderToolPermissionHook` 内部的精确映射如下（**Hook 预检通过后，真正调用业务接口时还会再校验一次 Controller 上的权限码**）：

- **采购单**
  - **创建与编辑草稿工具**：`purchase:create`（两个草稿工具均映射为 create）
  - **提交与取消工具**：`purchase:manage`
- **销售单**：创建与编辑草稿工具：`sales:create`；提交与取消工具：`sales:manage`
- **退货单**
  - **创建与编辑草稿工具**：读取参数 `returnType`：`PURCHASE_RETURN` → `purchase:create`，`SALES_RETURN` → `sales:create`
  - **提交与取消工具**：**按 `returnOrderId` 从数据库查出原退货单方向**再判定：`PURCHASE_RETURN` → `purchase:manage`，`SALES_RETURN` → `sales:manage`

退货提交/取消特意不采用模型传的方向参数，而是查库确定单据方向，防止模型写错或伪造 `returnType` 绕过管理权限。最终落到业务 Controller 时，接口自身的权限码同样生效（例如采购取消 Controller 为 `purchase:create`、编辑为 `purchase:create` 或 `purchase:manage`），因此只有同时满足两层权限检查的请求才能真正执行。

权限不足时，Hook 直接追加一条 `forbidden` 状态的 `ToolResponseMessage` 返回给模型节点（内容为“当前用户缺少该操作的业务权限，本次调用未执行”），**不生成确认卡片、不中断图**，由模型向用户解释无权限或改用其有权限的操作。

### 2. 流程知识门禁（`ProcessKnowledgeGuardHook`）

写工具在进入 HITL 前还需要核验对应的操作流程规则已经在会话内且版本有效。规则由服务端 `ProcessOperationRegistry` 绑定到 `(processCode, operationCode)`，**不信任模型传入的知识 ID 或规则名称**。规则缺失时通过受控服务补齐并让模型先理解规则，本轮工具不执行（返回 `NEED_PREREQUISITE_KNOWLEDGE`）。完整机制见[操作流程层](knowledge/process.md#写工具前置门禁)。

### 3. 业务服务最终校验

即使用户在确认卡片上点了“确认”，后端仍然重新检查：

- 实时权限与单据状态是否允许该动作（例如等待确认期间订单已被别人取消或审核）；
- 供应商/客户/仓库启用状态、供货关系有效性与报价、商品数量精度；
- 销售提交时的可用库存 `stock_qty - locked_qty` 并加行锁预占；退货提交/审核时的可退数量与采购退货原仓可用量。

AI 侧的门禁解决的是“模型不能在用户不知情或不懂规则时产生动作”，**不是额外的业务授权，也不能替代业务事务**。

## 单据动作参数与状态约束

### 创建与编辑参数

- 采购创建/编辑：供应商、仓库、预计到货日期、备注、完整明细列表；编辑额外带采购单 ID。编辑也必须带齐供应商、仓库和完整明细（确认卡片只用详情做展示底稿，不替工具补必填参数）；日期、备注、单价可按规则省略时另行处理。对应四种处置：直接确认、修改后确认、用户驳回、系统拒绝。
- 销售创建/编辑：客户与出库仓库替代供应商与入库仓库，**销售单价必填**；提交时后端锁定可用库存。
- 退货创建/编辑：退货方向、来源订单与明细、退货仓库和数量；退货来源单和仓库创建后不可修改，选错时需取消或删除后重建。编辑退货单查询可退数量必须排除当前退货单自身占用。

### 提交与取消参数

提交只带单据 ID，取消额外带原因。对应三种处置：同意、暂不执行、系统拒绝。

采购写动作的状态约束与后端业务服务保持一致（销售同构）：

- **草稿 `DRAFT`**：编辑：允许；提交：允许；取消：允许
- **待审核 `SUBMITTED`**：编辑：允许（预计到货/发货日期必填）；提交：不允许重复提交；取消：允许
- **已审核未入库/出库 `APPROVED`**：编辑：不允许；提交：不允许；取消：允许（需无已确认入/出库事实）
- **部分执行 / 全部完成**：编辑：不允许；提交：不允许；取消：不允许
- **已取消 `CANCELLED`**：编辑：不允许；提交：不允许；取消：后端幂等返回

## 单据 HITL 执行链路

采购、销售和退货的确认卡片与事件通道结构一致，但**落地执行的位置分两类**：

1. **采购创建由后端确认服务执行**：`OrderConfirmationService` 在用户确认后复核权限、流程规则与已有回执，通过后才调用采购创建服务，并持久化业务操作回执（按业务操作键识别已执行请求，重复确认直接返回已有回执，不重复建单）。
2. **其余动作由前端确认页调用业务接口执行**：编辑、提交、取消以及销售和退货的动作，由前端使用当前登录用户身份直接调用对应 ERP 业务 Controller，拿到真实结果后，再把回执交回主智能体检查点恢复运行。恢复时服务只能如实反映回执结果——如果前端已经调用了业务接口并产生了外部写入，不能假设一句“驳回”就能撤销已提交的写操作。

```mermaid
sequenceDiagram
    participant U as 用户与确认页
    participant H as HITL 确认服务
    participant G as 权限与流程门禁
    participant B as ERP 业务服务

    H->>G: 进入 HITL 前：权限预检 + 规则核验
    alt 缺少规则或版本过期
        G-->>H: 补齐规则（或临时凭证）
        H-->>U: 本次未执行，提示先了解规则
    else 规则与权限就绪
        H-->>U: 图中断存检查点，推送确认卡片
        alt 用户驳回
            U-->>H: 返回驳回原因
        else 采购创建
            U->>H: 确认参数（可直接或修改后确认）
            H->>H: 复核检查点、权限与幂等回执
            H->>B: 调用采购创建服务
            B-->>H: 返回单号并持久化回执
        else 前端执行动作
            U->>B: 前端带用户身份调业务接口
            B-->>U: 返回真实执行结果
            U->>H: 提交回执恢复检查点
        end
        H->>H: 写配对工具响应并恢复主图
        H-->>U: 模型按实际结果继续回复
    end
```

### 消息、轨迹与回执一致性

- 检查点中的 `ToolResponseMessage` 供模型继续推理；`ai_message` 表中的 `TOOL_RESULT` 供会话历史展示，两者按工具调用 ID（`callId`）对应。
- 订单工具消息使用 `ORDER_TOOL` 类型承载 `TOOL_CALL` / `TOOL_RESULT`（早期采购记录保留 `PURCHASE_ORDER` 类型做兼容展示）。
- 前端确认成功后按 `callId` 结束“等待用户确认”状态；接口调用失败时保留卡片等待状态并显示失败原因。
- 会话消息里为每次动作保存轻量状态记录（动作、状态、单号、单据 ID 与结果说明），前端按轮次展示，同一轮同一单据只展示最后一条状态。提交失败回传时，前端把当前单据参数一并带回：参数问题给修复建议并引导走编辑；业务规则问题不靠篡改参数绕过。

## 追问链路（`ask_user`）

追问与单据确认一样走图级中断，不在工具方法里阻塞等待 HTTP 请求：

```mermaid
flowchart TD
    M["模型输出 ask_user 工具调用"] --> V["AskUserValidationHook 校验 questions"]
    V -->|"参数非法（前 3 次）"| R["追加字段级错误 ToolResponseMessage<br/>不触发中断，回模型修正"]
    V -->|"连续第 4 次非法"| T["写入错误回执 + 最终说明<br/>jump_to=end 结束本轮（run 记失败）"]
    V -->|合法| H["HITL 中断并保存 Redis 检查点"]
    H --> E["SSE 推送 question 事件 + 保存 TOOL_CALL"]
    E --> F["前端追问表单"]
    F -->|提交答案| API["POST /questions/{id}/answer"]
    API --> C{"校验检查点与答案"}
    C -->|失败| Err["返回中文错误提示，前端卡片保留可重试"]
    C -->|成功| W["写入 ToolResponseMessage 并恢复主图"]
```

- **Hook 顺序**：`AskUserValidationHook` 是 `AFTER_MODEL` Hook，其 `order` 高于 HITL；由于 `AFTER_MODEL` Hook 逆序执行，它先于 `HumanInTheLoopHook` 运行。参数非法的 assistant 文字和非法 `TOOL_CALL`/`TOOL_RESULT` **不写入用户可见消息**，只记录在 `ai_agent_trace`。
- **防死循环上限**：连续 3 次修正仍非法时，第 4 次写入错误回执和给用户的最终说明，并以 `jump_to=end`（`canJumpTo` 已声明）结束图执行；运行状态记为失败，但最终说明文本会正常保存到 `ai_message` 供用户看到。
- **幂等与并发**：答案提交失败时检查点不推进，修正后可再次提交；重复提交已成功的答案返回“确认已失效”提示。追问期间前端保留输入框位置但禁止输入，未答完所有问题时禁用“下一步/提交”按钮。

## 实现参考

- 单据工具类：`erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/business/order/`（`purchase`、`sales`、`returnorder`）
- 确认与追问恢复：`agent/main/config/MainAgentConfiguration.java`（`OrderConfirmationService` Bean）、`clarification/ClarificationConfirmationService.java`
- Hook 实现：`agent/main/OrderToolPermissionHook.java`、`AskUserValidationHook.java`
