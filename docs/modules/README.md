# 模块总览

[项目首页](../../README.md) / [文档中心](../README.md) / 模块总览

## 模块概述

启衡 ERP 的功能模块分为两条主线：**传统进销存与经营业务模块**，以及**AI 智能体模块**。两类模块共享同一套数据库、登录身份与权限码，AI 模块的业务写入最终仍调用传统业务模块的服务。

本目录集中维护所有模块的主文档，保证每个模块只有一个权威入口。

## 一、传统业务模块

- **[系统与权限](system/README.md)** — 用户、部门、角色、权限目录与 Sa-Token 登录鉴权、接口权限与返回内容裁剪。
- **[商品管理](product/README.md)** — 分类树、商品资料、数量精度与交易快照、供货关系边界。
- **[采购管理](purchase/README.md)** — 供应商与供货关系、采购状态机、审核与分批入库、取消条件与并发控制。
  - 延伸专题：[供应商评分](purchase/supplier-scoring.md)
- **[销售管理](sales/README.md)** — 销售状态机、库存行锁与预占、防超卖、分批出库与取消释放。
- **[仓储管理](warehouse/README.md)** — 仓库档案、出入库与调整作业、库存余额/锁定/可用、流水台账与来源回写。
- **[退货管理](returns/README.md)** — 采购与销售退货统一建模、原单关联与可退量、双粒度锁防超退、执行与取消。
- **[经营工作台](dashboard/README.md)** — 首屏指标口径、权限裁剪、快照与趋势、待办与风险、排行与供应商表现。
  - 延伸专题：[工作台缓存与排行](dashboard/cache.md)

### 传统模块间的履约主线

```mermaid
flowchart TB
    P["商品管理（基础资料与精度）"] --> Pur["采购管理"]
    P --> Sal["销售管理"]
    Pur --> Wh["仓储管理（入/出库作业与库存余额）"]
    Sal --> Wh
    Pur --> Ret["退货管理"]
    Sal --> Ret
    Ret --> Wh
    Wh --> Dash["经营工作台与供应商评分数据"]
    style Wh fill:#e3f4ee,stroke:#31795e
```

## 二、AI 智能体模块

AI 模块的主入口是 **[AI 智能体](ai/README.md)**。内部按职责分为编排层、知识增强层、工具执行层、会话与技能层：

- **编排层**
  - [任务编排](ai/orchestration.md) — 主智能体 ReAct 循环、pro/flash 模型分工、Hook/Interceptor 链与检查点恢复。
- **[知识增强层](ai/knowledge/README.md)** — 三层知识总架构、前置注入与主动补查、各智能体注入范围与 Token 预算。
  - [指标语义层](ai/knowledge/metric.md) — 指标建模与同步、原句强查与提取并行、按角色与权限渲染。
  - [领域知识层](ai/knowledge/domain.md) — 父子块语义切片、同步与向量复用、四路召回与父块升级。
  - [操作流程层](ai/knowledge/process.md) — 流程规则检索、IK 描述向量、写工具前置规则门禁。
  - [检索与排序](ai/knowledge/retrieval.md) — 归一化 RRF 公式、在线五档评分与去重不递补策略。
  - [实验评测](ai/knowledge/evaluation.md) — 通用评测方案与指标口径、分阶段问题与改动对比、对照实验及公开数据一键复算。
- **工具执行层**
  - [SQL 查询](ai/query.md) — SQL 子图受控取数与只读连接池防线。
  - [数据分析与报告](ai/analysis.md) — Python 沙箱计算、需求预测与报告生成审阅。
  - [业务工具与人工确认](ai/operations.md) — 12 个单据写工具、权限与流程门禁、HITL 确认与追问。
- **会话与技能层**
  - [会话与记忆](ai/session.md) — 检查点与消息持久化、上下文压缩与经验记忆。
  - [技能管理](ai/skills.md) — 外部技能分组加载、索引注入与按需读取。
