# AI 智能体

[项目首页](../../../README.md) / [模块总览](../README.md) / AI 智能体

## 模块概述

AI 智能体是启衡 ERP 中负责经营问答、指标解释、受控取数、数据分析、报告生成和业务单据草拟/提交/取消的模块。它与 ERP 业务共用同一个身份与权限体系：**知识负责解释业务口径，工具负责获取当前事实或发起业务动作，业务服务始终保留最终权限、状态、数量校验**。

模块以主智能体 `main_agent`（基于 Spring AI Alibaba Graph 的 `ReactAgent`）为调度核心，围绕它构建了三层知识增强、SQL 查询子图、分析与报告子图、受控写工具与图级人工确认（HITL），以及跨轮会话记忆和外部技能体系。通用检索与本地模型并发控制由公共模块 `erp-search` 提供。

## 整体架构

```mermaid
flowchart TB
    UI["Vue AI 助手页（HTTP · SSE）"] --> Svc["MainAgentService<br/>会话锁 · 前置知识 · 预算准入"]
    Svc --> Ckpt[("Redis 检查点 RedisSaver")]
    Svc --> Agent["主智能体 main_agent<br/>ReactAgent · pro 模型"]
    Svc -.->|"System 知识注入"| Agent

    subgraph Tools["工具层（模型按需调用）"]
        direction LR
        Q["SQL 查询工具<br/>query_sql_data"]
        A["分析工具 analyzeData<br/>Python 沙箱计算"]
        W["业务写工具 ×12<br/>门禁 + 人工确认"]
        KT["知识工具 ×4<br/>主动补查"]
    end

    Agent --> Q
    Agent --> A
    Agent --> W
    Agent --> KT
    A --> Rep["报告 createReport<br/>撰写-审阅循环"]

    Q --> R1["只读连接池<br/>与 Druid 守卫"]
    A --> R2["Docker 沙箱与模型 API"]
    W --> R3["ERP 业务服务<br/>权限/状态/库存复核"]
    KT --> R4["知识数据源<br/>MySQL + ES + Ollama"]

    style Tools fill:#f7f4ff,stroke:#c4b3e8
```

## 子模块

- [任务编排](orchestration.md)
  - 主智能体 ReAct 循环、模型分工、Hook/Interceptor 链、RedisSaver 检查点与中断恢复
  - **对应技术点**：Spring AI Alibaba Graph、并发锁、新消息作废旧草稿
- [知识增强层](knowledge/README.md)
  - 指标语义层、领域知识层、操作流程层与统一检索排序、实验评测
  - **对应技术点**：MySQL + ES 双写、BM25/向量/精确召回、RRF、本地 4B 五档评分、Token 预算
- [SQL 查询](query.md)
  - 把业务取数需求转为受控只读 SQL，产出可复用数据集
  - **对应技术点**：授权 Schema、Druid AST 守卫、软删除与字段白名单、只读连接池、Druid Wall
- [数据分析与报告](analysis.md)
  - 分析智能体、Python 容器沙箱计算、需求预测工具与报告生成审阅
  - **对应技术点**：双容器池隔离、512MB/1 核限制、超时销毁补回、四节点撰写-审阅循环
- [业务工具与人工确认](operations.md)
  - 12 个单据写工具、可退数量查询、追问与图级 HITL 确认链路
  - **对应技术点**：权限预检、流程门禁、采购创建后端确认、回执幂等
- [会话与记忆](session.md)
  - 会话持久化、按轮次分页、上下文压缩、经验提取合并与检索
  - **对应技术点**：检查点与消息分离、压缩失败保留原文、经验目录按需检索
- [技能管理](skills.md)
  - 外部技能目录分组加载、索引注入与按需读取
  - **对应技术点**：`shared`/`main`/`analysis` 分组、热刷新、路径白名单

## 一次业务问答的协同示例

用户问：“东仓那批轴承账上有 100 件，为什么只能再卖 50 件？要是不够就帮我向常用供应商下一张采购草稿。”

1. **前置知识增强**：`MainAgentService` 在会话锁内准备知识。指标层强制检索“账面库存、锁定库存、可用库存”等指标口径；领域层判断是否涉及“为什么不够”并检索预占与多仓解释；流程层判断出现“下采购单”意图，检索创建采购订单规则。各层通过 Token 预算准入后写入会话共享 Map，并由拦截器渲染进主智能体 System 消息。
2. **授权取数与解释**：主智能体调用 `query_sql_data`（SQL 查询工具）传入指标口径与东仓条件，SQL 子图只查授权表并返回余额 100、锁定 50、可用 50 的数据集；主智能体结合指标公式和领域知识解释差额来自其他订单预占。
3. **业务写入与门禁**：模型调用 `prepare_purchase_order_draft`。执行前依次经过参数预检、`OrderToolPermissionHook` 权限检查、`ProcessKnowledgeGuardHook` 流程规则门禁，然后 `HumanInTheLoopHook` 触发中断，将检查点保存到 Redis 并向 SSE 推送确认卡片，会话运行状态记为 `WAITING_USER`。
4. **确认与落库**：用户在卡片上核对或修改供应商、数量后确认。后端 `OrderConfirmationService` 复核检查点、权限、流程规则与业务回执，调用采购服务创建草稿。业务服务重新校验供货关系、报价与价格精度，成功后写入业务回执防止重复确认，并将结果恢复给主图继续输出。

## 关键设计原则

- **知识与事实分离**：知识层告诉模型“可用库存 = 账面 − 锁定”的口径和预占的常见原因，但不会替模型编造“东仓现在锁了多少”——后者必须查数据库。
- **图级中断而非工具内阻塞**：HITL 确认和 `ask_user` 追问都在图执行层中断并落 Redis 检查点，刷新页面、SSE 断连或后端重启都不会丢失待确认状态。
- **权限不信任模型**：用户身份、会话归属、接口权限、可查询表范围全部从服务端运行上下文读取；模型传入的 `userId` 或知识 ID 不作为授权依据。
- **降级不造假**：知识层超时、本地模型评分失败或 SQL 查询不完整（`PARTIAL` / `NEED_INFO`）时，向模型明确返回限制说明，宁可少注入也不注入未核验内容。

## 运行前置条件概览

AI 默认开关为 `erp.ai.enabled=${ERP_AI_ENABLED:false}`，需要配置兼容 OpenAI 接口的主模型密钥（`DEEPSEEK_API_KEY` 等）、只读数据库连接（`ERP_AI_SQL_URL` / `ERP_AI_SQL_USERNAME` / `ERP_AI_SQL_PASSWORD`）才会完整启用主图与取数。

三层知识还需要本地 Ollama（默认生成与评分模型 `qwen3:4b-instruct-2507-q4_K_M`，上下文窗口 8192；向量模型 `qwen3-embedding:0.6b`，1024 维）、Elasticsearch（索引白名单 `ai_metric`、`ai_domain_knowledge`、`ai_process_knowledge`）以及对应的 MySQL 知识表与种子数据。Python 沙箱依赖 Docker 环境和沙箱镜像（默认 `erp-ai-sandbox:local`）。

具体配置项与环境变量说明见[配置与敏感信息](../../deployment/configuration.md)；知识种子初始化清单见[知识增强层](knowledge/README.md#初始化与运行资源说明)。

## 实现参考

- 主图装配：`erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/agent/main/config/MainAgentConfiguration.java`
- 运行与检查点服务：`agent/main/MainAgentService.java`
- 三层知识能力层：`capability/knowledge/`（`metric`、`domain`、`process`）
- 接入与门禁层：`agent/knowledge/`（`hook`、`interceptor`、`budget`、`renderer`、`guard`、`tool`）
- 公共检索模块：`erp-server/erp-search/`
