# 系统与权限

[项目首页](../../../README.md) / [模块总览](../README.md) / 系统与权限

## 模块概述

系统与权限模块维护部门、用户、角色与权限目录，登录会话与接口鉴权由 `erp-security` 基于 Sa-Token 实现。采购、销售、仓储、退货、工作台和 AI 智能体共用同一套用户身份与权限码。

前端菜单隐藏只影响导航展示；真正的安全边界在后端，由全局登录拦截、接口权限码检查和各业务查询的授权范围共同决定。

## 核心对象与关系

- **部门 `sys_dept`**：职责：描述组织层级；关键约束：调整父部门时检查目标存在性与层级关系
- **用户 `sys_user`**（职责：登录账号与人员资料）
  - **关键约束**：关联角色与部门；账号状态决定能否建立会话
- **角色 `sys_role`**（职责：权限集合的载体）
  - **关键约束**：通过用户角色关系授权，角色编码与权限编码分开维护
- **权限目录 `sys_permission`**（职责：菜单、按钮与接口权限码）
  - **关键约束**：权限码形如 `purchase:query`、`dashboard:overview:query`

角色与权限的具体表结构见[数据库关系](../../database/relations.md)和[系统模块表结构](../../database/schema/system.md)。

## 三层访问控制

一次请求进入业务模块时，依次经过三道检查：

1. **登录态检查**：`SaTokenDispatchInterceptor` 继承 Sa-Token 的 `SaInterceptor`，默认规则为 `StpUtil.checkLogin()`。它专门处理了 SSE 等场景的异步分发（`ASYNC`）：初次请求已通过认证时复用认证标记，未通过认证的异步或错误分发直接拒绝，避免流式响应绕过登录态。
2. **接口权限检查**：Controller 方法入口显式调用 `StpUtil.checkPermission("...")`。`StpInterfaceImpl` 从当前请求上下文 `UserContext.getCurrentUser()` 读取权限码列表和角色编码，不依赖前端传值。
3. **返回内容裁剪与业务校验**：即便通过接口入口权限，返回的数据区块、可查询的表和单据操作仍需按具体业务权限进一步处理（见下节）。

## 业务数据访问与权限边界

权限码控制“能否调用某个接口或查看某类数据”，不等同于统一的“按部门隔离所有业务行”。本项目中：

- **工作台按区块裁剪**：入口先校验 `dashboard:overview:query`，随后 `DashboardPermissionGuard` 和各 Loader 分别判断销售、采购、仓储、供应商和系统异常权限。无权限的固定指标数值及对比基线返回 `null` 而不是 `0`；同时依赖销售和采购的“毛利额”卡片在任一权限缺失时不可见，避免用减法反推无权限金额。详见[经营工作台](../dashboard/README.md)。
- **AI 取数按表与模块授权**：SQL 子图只向模型暴露当前用户授权范围内的表与列，指标语义层还会校验指标归属模块（`moduleCode`）及底层物理表是否在授权目录内。用户无某模块权限时，指标层直接跳过检索，不返回全量兜底结果。
- **AI 写操作不扩大权限**：主智能体从服务端运行上下文获取可信用户 ID，进入人工确认前还会检查对应业务权限（如销售创建/修改需 `sales:create`，提交/取消需 `sales:manage`；采购对应 `purchase:create` / `purchase:manage`）。权限不足时只向模型返回 `forbidden` 工具结果，不生成确认卡片。即使确认通过，业务服务仍重新执行自身的权限、状态与数量校验。详见[业务工具与人工确认](../ai/operations.md)。
- **乐观锁与状态并发**：单据更新携带版本号（`version`）并校验当前状态，旧页面提交或并发重复审核会以业务异常拒绝，而不是静默覆盖。

## 跨模块使用身份

- **传统业务 Controller**
  - **身份来源**：`StpUtil` + `UserContext`
  - 从 Sa-Token 会话和服务端用户上下文取得身份
- **主智能体与写工具 Hook**
  - **身份来源**：服务端注入的 `TrustedToolContextInterceptor` / 会话上下文
  - 模型参数里的用户 ID 不被信任
- **SQL 子图**
  - **身份来源**：工具上下文中的用户权限与会话归属
  - `SqlGraphService` 校验会话归属当前用户后才启动查询

## 实现参考

- 认证与拦截：`erp-server/erp-security/src/main/java/com/qiheng/erp/security/interceptor/SaTokenDispatchInterceptor.java`、`StpInterfaceImpl.java`
- 用户、角色、权限服务：`erp-server/erp-system/src/main/java/com/qiheng/erp/system/service/impl/`
- 工作台权限守卫：`erp-server/erp-dashboard/src/main/java/com/qiheng/erp/dashboard/permission/DashboardPermissionGuard.java`
