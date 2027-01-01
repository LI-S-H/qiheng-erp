<div align="center">
  <img src="erp-web/src/assets/brand/qiheng-logo-full.svg" alt="启衡 ERP" width="88" />
  <h1>启衡 ERP</h1>
  <p><strong>进销存一体化经营管理系统 · 经营工作台 · 三层知识增强的 AI 智能体</strong></p>
  <p>
    <img src="https://img.shields.io/badge/Java-21-ED8B00?logo=openjdk&amp;logoColor=white" alt="Java 21" />
    <img src="https://img.shields.io/badge/Spring%20Boot-3.5.8-6DB33F?logo=springboot&amp;logoColor=white" alt="Spring Boot 3.5.8" />
    <img src="https://img.shields.io/badge/Spring%20AI%20Alibaba-1.1.2.0-1677FF" alt="Spring AI Alibaba 1.1.2.0" />
    <img src="https://img.shields.io/badge/Vue-3.5-4FC08D?logo=vuedotjs&amp;logoColor=white" alt="Vue 3.5" />
    <img src="https://img.shields.io/badge/TypeScript-5.7-3178C6?logo=typescript&amp;logoColor=white" alt="TypeScript 5.7" />
    <img src="https://img.shields.io/badge/MySQL-8-4479A1?logo=mysql&amp;logoColor=white" alt="MySQL 8" />
    <a href="LICENSE"><img src="https://img.shields.io/badge/License-Apache_2.0-blue.svg" alt="License: Apache 2.0" /></a>
  </p>
</div>

<div align="center">
  <a href="docs/architecture/README.md">系统架构</a> ·
  <a href="docs/modules/README.md">模块总览</a> ·
  <a href="docs/modules/ai/README.md">AI 智能体</a> ·
  <a href="docs/modules/ai/knowledge/README.md">知识增强层</a> ·
  <a href="docs/modules/ai/knowledge/evaluation.md">实验评测</a> ·
  <a href="#界面预览">界面预览</a> ·
  <a href="#快速启动">快速启动</a> ·
  <a href="docs/README.md">文档中心</a>
</div>

## 项目简介

启衡 ERP 是一套围绕**订单履约与库存精度**构建的进销存一体化系统，业务链路覆盖商品与基础资料、采购、销售、仓储、采购/销售退货、经营工作台，以及重点建设的 **AI 智能体**。

后端采用 **Maven 多模块、单体部署**：12 个 Maven 模块由 `erp-admin` 统一组装成一个 Spring Boot 3 应用运行（不是微服务架构）；前端为独立的 Vue 3 + TypeScript 单页应用，通过 HTTP 与 SSE 与后端交互。

在这个系统里，传统业务负责“把货和账管准”，AI 智能体负责“把口径讲清、把数据查准、把分析做深、把操作控住”。两者共用同一套身份权限与业务服务：AI 写单据最终仍走采购、销售、退货自身的业务校验，不绕过库存和权限规则。

## 核心亮点

- **库存精度优先的进销存闭环**：区分账面库存、锁定库存与可用库存；销售提交时行锁预占防超卖，审核只生成仓库作业，仓库分批确认后才改库存并回写来源单；逆向退货按原单实际履约量核算可退上限。
- **异步解耦的供应商评分**：价格、交付、质量、服务四维加权；通过 5 分钟合并窗口 + RocketMQ 延迟消息 + Redisson 锁 + Lua 幂等缓存 + 每日校正实现重算，避免拖累收货主事务。
- **一致性设计细致的实时工作台**：首屏指标、昨日/月末快照、近 30 天净额趋势、库存风险、商品排行各有更新节奏；商品排行通过四段 Lua 脚本实现增量更新、全量重建缓冲回放与同快照读取。
- **三层知识增强的 AI 智能体**：指标语义层（原句强查 + 提取并行，无向量）、领域知识层（父子块语义切片 + 四路召回 + 父块覆盖率升级）、操作流程层（IK 分词 + 描述向量 + 写工具前置门禁）各司其职，统一采用归一化 RRF、本地 4B 模型五档评分与会话级 Token 预算。
- **受控取数与受控写入**：SQL 子图基于授权 Schema + Druid AST 守卫（单条 SELECT、字段白名单、软删除条件）+ 独立只读连接池执行；业务写操作经过权限预检、流程规则门禁与图级人工确认（HITL），检查点落 Redis，重启或断线可恢复。
- **可复现的检索调优实验**：公开 80 轮业务题集、929 项知识标注与复算脚本。三层联合优化将必需知识召回率从 79.4% 提至 89.5%，加权精确率从 70.6% 提至 78.3%。[查看实验对照](#知识注入效果与实验演进)

## 界面预览

以下画面由项目的 Vue 页面在浏览器中渲染。业务数据、AI 回答和待确认单据均为模拟示例，截图过程未调用模型或写入订单。

### 1. 经营工作台

![工作台的经营指标、业务待办和采购订单阶段](docs/assets/screenshots/dashboard.png)

从销售额、毛利和库存风险发现异常，再从待办进入对应单据。[工作台设计](docs/modules/dashboard/README.md)介绍了各项数据的刷新节奏。

<details>
<summary><strong>2. 采购订单与履约进度</strong>（展开查看）</summary>

![采购订单管理](docs/assets/screenshots/purchase-orders.png)

按单据状态（草稿、待审核、待入库、部分入库、已入库、已取消）追踪采购进度；订单审核只生成待确认入库作业，实际库存变动统一由仓库确认入库时写入。

</details>

### 3. AI 经营问答 · 为什么有 100 件货却只能再卖 50 件？

![AI 解释库存可用量](docs/assets/screenshots/ai-inventory-qa.png)

两张已提交的销售订单分别预占 30 件和 20 件，可用库存为 100 − 30 − 20 = 50 件。销售草稿不占库存。若两单都要履约，新增需求超过 50 件时需要先补货。

<details>
<summary><strong>4. AI 采购草稿与人工确认（HITL）</strong>（展开查看）</summary>

![AI 采购草稿人工确认](docs/assets/screenshots/ai-hitl-confirm.png)

模型起草采购单后图执行挂起，弹窗展示供应商、仓库、商品明细与金额供核对；用户可直接确认创建、修改参数后确认，或驳回并说明调整方向，AI 根据实际执行结果继续对话。

</details>

## 整体系统架构

```mermaid
flowchart TB
    UI["Vue 3 前端<br/>工作台与单据<br/>AI 对话"] -->|"HTTP · SSE"| API["Spring Boot<br/>Sa-Token 鉴权"]

    API --> BIZ["商品与进销存<br/>采购与销售<br/>仓储与退货"]
    API --> DASH["经营工作台<br/>趋势与排行<br/>风险与待办"]
    API --> AI["AI 智能体<br/>取数与分析<br/>业务操作"]

    BIZ --> DB[("MySQL 8<br/>业务与知识")]
    BIZ -.-> MQ["RocketMQ<br/>评分与异常消息"]

    DASH --> R[("Redis + Redisson<br/>缓存与排行<br/>锁与检查点")]
    AI --> R
    AI --> DB
    DASH --> DB

    AI --> SR["erp-search<br/>检索与排序"]
    AI --> LLM["外部模型服务<br/>pro / flash 推理"]
    AI --> PY["Python 沙箱池<br/>Docker 隔离计算"]

    SR --> ES[("Elasticsearch<br/>知识索引")]
    SR --> OL["Ollama<br/>评分与向量"]

    classDef ui fill:#eef2ff,stroke:#657ec8,color:#18336b
    classDef biz fill:#e3f4ee,stroke:#31795e,color:#114234
    classDef ai fill:#f3ebff,stroke:#8358c7,color:#3d1d75
    classDef inf fill:#fff4df,stroke:#b17b35,color:#684410
    class UI,API ui
    class BIZ,DASH biz
    class AI,SR ai
    class DB,MQ,R,LLM,PY,ES,OL inf
```

所有业务模块、工作台与 AI 都运行在 **`erp-admin` 组装的同一个 Spring Boot 进程**中。工作台与 AI 从同一套 MySQL 业务记录取数；AI 会话检查点、工作台缓存和业务分布式锁共用 Redis/Redisson。Maven 模块间的精确依赖方向见[后端工程说明](erp-server/README.md)。

## 核心业务流程

进销存的核心主线是**业务单据、仓库作业、库存流水与余额分离**：审核订单不直接改库存，仓库确认作业才改变实物余额并回写来源履约进度。

```mermaid
flowchart TB
    PO["采购订单"] --> PI["审核后生成<br/>采购入库单"]
    SO["销售订单"] --> SOB["提交时预占<br/>审核后生成<br/>销售出库单"]
    PO --> PR["采购退货单"]
    SO --> SR["销售退货单"]
    PR --> POut["退货出库作业"]
    SR --> SIn["退货入库作业"]

    PI --> C["仓库确认收发货<br/>同一事务内<br/>更新余额与流水<br/>回写履约进度"]
    SOB --> C
    POut --> C
    SIn --> C

    C --> Stock[("库存余额<br/>warehouse_stock<br/>流水台账<br/>stock_bill")]
    Stock --> D1["来源单据进度<br/>出入库与退货量"]
    Stock --> D2["工作台与评分<br/>趋势与排行<br/>供应商评分"]
    Stock --> D3["AI 授权查询<br/>库存分析"]

    style C fill:#e3f4ee,stroke:#31795e
    style Stock fill:#fff4df,stroke:#b17b35
```

用一个数字例子直观说明预占与可用量：东仓账面库存 100 件、已有其他业务锁定 20 件（可用 80 件）。新客户下单 30 件并提交后，可用量降为 50 件；仓库第一批发出 10 件时，**账面从 100 变 90、锁定从 50 变 40，可用量仍是 50**——预占的库存只被消耗一次，剩余 20 件继续为这张订单保留。更多并发控制机制见[业务架构](docs/architecture/business.md)。

## 特色技术实现速览

- **同仓多商品并发抢库存导致超卖或死锁**
  - **解决方案与取舍**：商品 ID 去重升序后逐行 `SELECT ... FOR UPDATE`，锁内按最新 `stock_qty - locked_qty` 判断可用量；来源单分布式锁在事务内加锁、`afterCompletion` 释放并在锁内二次校验状态版本，防 TOCTOU 问题。
  - **深入阅读**：[销售管理](docs/modules/sales/README.md) · [业务架构](docs/architecture/business.md)
- **高频入库触发供应商评分拖慢收货、MQ 重投导致重复算分**
  - **解决方案与取舍**：收货事务提交后（`afterCommit`）再触发；Redis Pending 5 分钟合并窗口 + RocketMQ 第 9 级延迟消息；消费者比对 `batchNo` 防旧窗口误删新数据；质量金额 Lua 脚本用 `applied:` 标记幂等累加；凌晨定时任务校正兜底。
  - **深入阅读**：[供应商评分](docs/modules/purchase/supplier-scoring.md)
- **排行榜定时全量重建覆盖重建期间的实时增量**
  - **解决方案与取舍**：Redisson watchdog 锁 + `rebuilding` 标记；增量 Lua 判断处于重建期则写入 List 缓冲队列；临时 `:new` 双键校验 `RENAME` 后原子回放缓冲并关闭窗口。
  - **深入阅读**：[工作台缓存与排行](docs/modules/dashboard/cache.md)
- **业务知识“召回不全”与“噪声泛滥”互相拉扯**
  - **解决方案与取舍**：不为三层知识套同一套检索模板——指标层不做前置判断、原句 BM25 与模型提取并行以降低口径遗漏风险；领域层父子块语义切片 + 四路召回 + 父块覆盖率升级；流程层仅描述向量化并加相关性预过滤；统一归一化 RRF + 本地 4B 五档评分，先截 TopK 再去重（不递补）。
  - **深入阅读**：[知识增强层](docs/modules/ai/knowledge/README.md) · [检索与排序](docs/modules/ai/knowledge/retrieval.md)
- **大模型直接查库泄密或误执行写操作**
  - **解决方案与取舍**：读侧四道防线（授权 Schema → Druid AST 守卫含软删除与列白名单 → 独立只读小连接池与 Druid Wall → 只读会话与行数/超时上限）；写侧四道门禁（权限预检 → 流程规则门禁 → 图级 HITL → 业务服务复核与回执幂等）。
  - **深入阅读**：[SQL 查询](docs/modules/ai/query.md) · [业务工具与人工确认](docs/modules/ai/operations.md)

## AI 智能体概览与实验成果

### 模块整体架构

> 东仓这批轴承账上有 100 件，为什么只能再卖 50 件？如果不够，帮我起草一张采购单。

会话服务先补充业务知识，主智能体再根据问题选择工具。下面以这次从查库存到起草采购单的请求为例。

```mermaid
flowchart TB
    S["AI 会话服务<br/>准备本轮上下文"]
    S --> K1["指标语义<br/>可用库存怎么算"]
    S --> K2["领域知识<br/>为什么会预占"]
    S --> K3["操作流程<br/>建单需要哪些条件"]
    K1 & K2 & K3 --> M["主智能体<br/>按需调用工具"]
    M --> Q["数据查询"]
    M --> A["分析与报告"]
    M --> O["业务单据"]
    M --> R["知识补查"]
    Q --> QR["授权范围校验<br/>只读 SQL"]
    A --> AR["Python 沙箱<br/>报告审阅"]
    O --> ORule["权限与规则检查<br/>人工确认后写入"]
    R --> RR["指标、领域与流程<br/>按需检索"]
    classDef k fill:#fff4df,stroke:#b17b35,color:#684410
    classDef m fill:#f3ebff,stroke:#8358c7,color:#3d1d75
    classDef t fill:#e3f4ee,stroke:#31795e,color:#114234
    classDef r fill:#eef2ff,stroke:#657ec8,color:#18336b
    class K1,K2,K3 k
    class M m
    class Q,A,O,R t
    class S,QR,AR,ORule,RR r
```

1. **确定口径**。指标知识给出可用库存的计算方式，领域知识解释销售订单如何预占库存。
2. **核实差额**。主智能体在用户授权范围内查询库存和关联订单。示例中两张订单分别预占 30 件和 20 件，因此还可销售 50 件。
3. **确认建单**。若需补货，主智能体收集采购参数。权限与流程规则检查通过后，系统展示确认卡片。用户核对或修改参数并确认后，采购服务才创建草稿。

- **三层知识各管一件事**：指标语义知识统一“这个词怎么算、查哪张表”的口径（目录共 55 个指标、54 个启用，按用户权限控制可见范围）；领域业务知识解释“为什么会这样”（如预占、多仓、退货对库存的影响）；操作流程规则说明“什么状态下能做什么操作”，同时用来在写工具执行前检查模型是否了解规则。如果模型觉得前置注入的知识不够，还可以主动调用 4 个知识查询工具再查一次。
- **模型怎么分工**。外部模型中，`pro` 负责对话和复杂分析，`flash` 负责生成 SQL、压缩上下文和整理经验。两者都使用 OpenAI 兼容接口，可通过环境变量切换模型。Ollama 上的本地 4B 模型负责提取关键词、改写问题和评估候选知识的相关性，减少外部接口调用。
- 各子模块的实现细节（检查点恢复、SQL 安全守卫、沙箱隔离、HITL 确认协议等）见 [AI 智能体模块文档](docs/modules/ai/README.md)。


### 知识注入效果与实验演进

评测关注**模型在回答前实际看到了哪些知识**。用固定的多轮对话复现用户追问，逐轮检查必需知识是否及时出现，再按整段会话统计有用和无关的内容。以下结果衡量知识注入质量，不代表最终回答的准确率。

#### 三层联合评测 · 80 轮

用 10 组业务对话，每组连续追问 8 轮。基线和优化方案交替运行各 3 次，下表展示三次均值，箭头表示从基线（U0-alt）到优化方案（U3-final）的变化。

| 知识层 | 必需点 | 必需召回率 | 加权精确率 | 明显无关项 |
|---|---:|---:|---:|---:|
| 指标语义 | 100 | 88.0% → **88.7%** | 89.0% → **88.8%** | 6 → 6 |
| 领域知识 | 56 | 71.4% → **89.3%** | 59.3% → **79.4%** | 23 → 11 |
| 操作流程 | 9 | 33.3% → **100%** | 75.2% → **66.4%** | 10 → 12 |
| **三层整体** | **165** | 79.4% → **89.5%** | 70.6% → **78.3%** | 39 → 29 |

指标层表现稳定，领域层多命中 10 个必需点，同时减少了 12 项明显无关知识。流程层虽命中全部 9 个必需点，却带入了更多无关规则。三层知识准备耗时 P50 从 7.90 秒增至 10.60 秒。

#### 操作流程专项评测 · 40 轮

为检验流程规则能否用在当前操作上，另选 8 组对话、31 个必需点。先用联合实验的流程配置在新题上重测，得到基线 E0，再与 E4 对比。

| 流程方案 | 必需命中 | 必需召回率 | 加权精确率 | 明显无关项 | 准备耗时 P50 |
|---|---:|---:|---:|---:|---:|
| E0 基线 | 30/31 | 96.8% | 83.1% | 7 | 3.63 秒 |
| E4 优化后 | 29/31 | **93.5%** | **95.2%** | **2** | 3.57 秒 |

同一套专项题上，流程加权精确率提高了 **12.1 个百分点**，平均注入 Token 减少 **25.5%**，代价是少命中 1 个必需点。

#### 评测口径

- **召回率 R** 看必需知识在需要时命中了多少。
- **加权精确率 P** 将会话中去重后的知识分为必需 A、直接相关 B、边界辅助 C 和明显无关 D。有效分值为 `V = A + 0.7B + 0.2C`，按 `P = V / (V + 2D)` 对明显无关项加倍扣分。整体精确率先合并同一会话的三层知识，逐个会话计算 P，再对有知识注入的会话取平均。
- **准备耗时 P50** 是从开始准备知识到完成上下文渲染的中位耗时，不含主模型生成回答的时间。

#### 实验如何演进

1. **从 2B 到 4B**。最初全用 2B 时，整体召回率为 63.6%，加权精确率为 61.5%。反转候选顺序后，60.5% 的指标评分发生变化。改用 4B 并将指标阈值设为 0.70、每轮最多保留 6 条后，指标单层召回率达到 89.0%，加权精确率达到 88.9%。早期标注集与联合实验不同，早期数据仅用于说明选型过程。
2. **三层统一用 4B**。混用 2B 和 4B 时，共享显存和排队增加了超时风险。统一模型后，修正流程评分返回格式，优化领域问题改写并调整检索权重，再收紧流程筛选条件。联合实验中少注入了 10 条明显无关知识，准备耗时中位数增加 2.70 秒。
3. **单独优化流程规则**。保留原文档描述和前置判断，改写评分提示词，让模型判断规则对当前操作的实际帮助。E4 的检索分和模型分各占一半，阈值提高到 0.75，每轮最多保留 3 条，去重后不递补。

4. **减少纯操作时的无关知识**。用户说“数量改成两百件”时，数字是操作参数。G6 让指标提取模型同时判断是否需要口径，领域层只在需要业务背景时补充解释。两层都复用已有模型调用，流程层沿用 E4。

#### 前置判断联合回归 · 120 轮

合并前两组会话并补齐跨层标注，共 18 组对话、213 个必需点。两次实验均开启三层，使用同一批问题和原始标注。

| 方案 | 必需召回率 | 加权精确率 | F1 | 明显无关项 | 准备耗时 P50 / P95 |
|---|---:|---:|---:|---:|---:|
| 接入前 | 90.6% | 63.4% | 0.746 | 89 | 9.86 / 11.46 秒 |
| **G6** | 88.3% | **68.0%** | **0.768** | **61** | **8.37** / 12.66 秒 |

G6 少带入 28 项明显无关知识，平均每轮少注入约 518 Token。代价是必需点净少命中 5 个，慢请求耗时增加。当前采用指标 M1 v3、领域 D2 v2 和流程 E4。[查看分层结果与选型依据](docs/modules/ai/knowledge/evaluation.md#前置判断联合回归)

每个阶段的具体参数改动、J 系列模型组合对照、原始逐轮数据（CSV）和 Python 复算脚本见[实验评测](docs/modules/ai/knowledge/evaluation.md)。

## 技术栈及实际用途

- **后端与工程基础**
  - **Java 21 + Spring Boot 3.5.8 + Maven 12 模块**：多模块解耦，最终打包为一个 `erp-admin` 可执行 JAR；Java 21 虚拟线程用于指标层原句检索与模型提取并行。
  - **Sa-Token**：登录会话、接口权限码检查（`StpUtil.checkPermission`），含 SSE 异步分发的登录态保护。
  - **MyBatis-Plus + MySQL 8**：业务数据访问与乐观锁；库存行 `SELECT ... FOR UPDATE` 行锁、逻辑删除与关联查询。
  - **Druid（SQL Parser + Wall + 连接池）**：AI SQL 的 AST 解析守卫与独立只读连接池防火墙。
- **缓存与消息**
  - **Redis + Redisson**：工作台快照与趋势缓存（ZSet/Hash/String）、Lua 排行更新、分布式锁（评分合并锁、来源单操作锁、排行重建 watchdog 锁、AI 会话锁）以及图检查点（`RedisSaver`）。
  - **RocketMQ**：供应商评分第 9 级（5 分钟）延迟消息触发重算、工作台系统异常异步上报与重试。
- **AI 与检索**
  - **Spring AI 1.1.2 / Spring AI Alibaba 1.1.2.0**：`ReactAgent`、Hook/Interceptor 扩展、`HumanInTheLoopHook` 图级中断与恢复、报告图与 SQL 子图编排。
  - **外部 OpenAI 兼容模型（pro / flash 双角色）**：pro 负责主对话与分析，flash 负责 SQL 生成、摘要和经验整理；通过 `OPENAI_COMPAT_BASE_URL`、`OPENAI_COMPAT_MODEL_PRO`、`OPENAI_COMPAT_MODEL_FLASH` 等环境变量灵活配置。
  - **Elasticsearch（官方 Java Client，IK 分词）**：三层知识检索投影、BM25、1024 维 kNN 向量检索与索引别名轮换。
  - **Ollama 本地模型服务**：本地知识模型 `qwen3:4b-instruct-2507-q4_K_M`（提取、改写、五档评分）与向量模型 `qwen3-embedding:0.6b`（1024 维）。
  - **Docker / Python 沙箱池**：分析专用容器池执行 Python 计算，支持隔离网络、512MB 内存与 1 核 CPU 限额。
- **前端**
  - **Vue 3.5 + Vite 6 + TypeScript 5.7 + Pinia**：业务单页应用、共享请求节流与状态管理。
  - **shadcn-vue / reka-ui + Tailwind CSS 4**：业务表单、树形表格、工作台卡片、AI 流式对话与 HITL 确认交互。

## 快速启动

### 1. 环境准备

- **基础运行**：JDK 21、Maven 3.9+、Node.js 20+、npm、MySQL 8、Redis、RocketMQ。
- **按需启用 AI**：Elasticsearch（需安装与 ES 版本匹配的 IK 分词器）、Ollama（拉取 `qwen3:4b-instruct-2507-q4_K_M` 和 `qwen3-embedding:0.6b`）、OpenAI 兼容模型 API Key（`DEEPSEEK_API_KEY` 或 `OPENAI_COMPAT_API_KEY`）、Docker（用于 Python 沙箱）。

请在**独立测试环境**启动，不要直接连接生产库。连接参数通过环境变量提供，见[配置与敏感信息](docs/deployment/configuration.md)。

### 2. 初始化数据库

创建 MySQL 8 空测试库后，按顺序执行：

1. [01-schema.sql](docs/database/init/01-schema.sql)：基础业务表、索引与约束。
2. [02-system-demo.sql](docs/database/init/02-system-demo.sql)：部门、角色、权限目录、测试用户与角色权限关系。
3. **（启用 AI 时追加）** [03-ai-metadata.sql](docs/database/init/03-ai-metadata.sql)（取数白名单，会清空原表配置，仅限空测试库）和 [04-ai-metric-seed.sql](docs/database/init/04-ai-metric-seed.sql)（指标语义种子）。
4. **启用领域检索**时，另执行[领域知识建表脚本](docs/plans/domain-rag-v1/schema.sql)。基础脚本已含流程知识表，领域文档和知识块表需单独创建。

> 如需带业务数据的演示环境，可继续导入[模拟数据](docs/database/demo-data/README.md)并执行包内规则检查与 Redis 编号序列同步。启用三层知识还需导入领域文档与流程规则种子并同步到 ES，首次启动请先按[知识增强层初始化说明](docs/modules/ai/knowledge/README.md#初始化与运行资源说明)配置模型、种子目录与导入步骤。仅执行空库 SQL 不会自动把知识种子写入 ES。

详细初始化条件见[空测试库初始化](docs/database/init/README.md)。

### 3. 启动后端

配置好数据源、Redis、RocketMQ 连接（默认 profile 见 `application.yml`），在 `erp-server/` 目录执行：

```bash
mvn -pl erp-admin -am package -DskipTests
java -jar erp-admin/target/erp-admin-1.0.0-SNAPSHOT.jar
```

后端默认端口为 **`8081`**（可通过环境配置覆盖）。只想先跑通传统业务而不启用 AI 时，保持 `ERP_AI_ENABLED=false`（默认即为 `false`）即可。

### 4. 启动前端

在 `erp-web/` 目录执行：

```bash
npm ci
# 后端默认端口为 8081，开发代理默认指向 8080，因此显式指定后端地址
export VITE_PROXY_TARGET=http://localhost:8081   # Windows PowerShell: $env:VITE_PROXY_TARGET="http://localhost:8081"
npm run dev
```

前端开发服务器默认端口为 `5173`，`/api` 请求会去掉 `/api` 前缀后代理到 `VITE_PROXY_TARGET`。

### 5. 登录与演示账号

`02-system-demo.sql` 初始化账号的密码哈希已实测核对对应密码 **`123456`**（仅限本地隔离测试使用）：

- **管理员账号**：`admin` / `123456`（全部权限，可查看完整工作台、单据与 AI 功能）。
- **分角色账号**：`purchase01`（采购）、`sales01`（销售）、`warehouse01`（仓储）、`manager01`（业务主管），密码均为 `123456`。

建议先用 `admin` 熟悉全流程，再切换 `warehouse01` 等无采购/销售维护权限的账号，体验接口权限拦截、返回内容裁剪以及 AI 工具调用前的权限预检效果。

### 6. Docker 一键编排（可选）

仓库 `deploy/` 目录提供了基础设施与应用服务的 Compose 编排及配置模板，适合快速拉齐依赖环境。镜像构建、挂载目录（含只读技能目录与沙箱配置）与初始化步骤见 [Linux Docker 部署](docs/deployment/docker.md)。

## 模块与文档导航

所有模块主文档统一放在 `docs/modules/`，每个模块只有一个权威入口。

- **传统业务模块**
  - [系统与权限](docs/modules/system/README.md)、[商品管理](docs/modules/product/README.md)、[采购管理](docs/modules/purchase/README.md)、[销售管理](docs/modules/sales/README.md)、[仓储管理](docs/modules/warehouse/README.md)、[退货管理](docs/modules/returns/README.md)
  - 延伸专题：[供应商评分](docs/modules/purchase/supplier-scoring.md)（四维公式、180 天窗口与延迟重算）、[工作台缓存与排行](docs/modules/dashboard/cache.md)（Lua 原子更新与双键重建回放）
- **AI 智能体模块**
  - 主入口与编排：[AI 智能体](docs/modules/ai/README.md)、[任务编排](docs/modules/ai/orchestration.md)
  - 工具执行层：[SQL 查询](docs/modules/ai/query.md)、[数据分析与报告](docs/modules/ai/analysis.md)、[业务工具与人工确认](docs/modules/ai/operations.md)
  - 会话与技能：[会话与记忆](docs/modules/ai/session.md)、[技能管理](docs/modules/ai/skills.md)
  - [知识增强层](docs/modules/ai/knowledge/README.md)
    - [指标语义层](docs/modules/ai/knowledge/metric.md)、[领域知识层](docs/modules/ai/knowledge/domain.md)、[操作流程层](docs/modules/ai/knowledge/process.md)
    - [检索与排序](docs/modules/ai/knowledge/retrieval.md)、[实验评测](docs/modules/ai/knowledge/evaluation.md)
- **全局架构与工程资料**
  - [系统架构](docs/architecture/README.md) · [业务架构](docs/architecture/business.md) · [模块总览](docs/modules/README.md) · [后端工程说明](erp-server/README.md)
  - [部署与运维](docs/deployment/README.md) · [本地开发环境](docs/deployment/local.md) · [配置与敏感信息](docs/deployment/configuration.md)
  - [数据库资料](docs/database/README.md) · [数据库业务关系](docs/database/relations.md) · [OpenAPI 接口契约](docs/api/erp-openapi.yaml)
  - [开发规范](docs/development/README.md) · [测试资料](docs/testing/README.md) · [文档中心](docs/README.md)（完整目录）


## 项目目录结构

```text
ERP_new/
├── README.md                      # 项目首页（本文件）
├── erp-server/                    # Maven 多模块后端（12 模块单体部署）
│   ├── erp-admin/                 # 启动入口与全局装配（打包入口）
│   ├── erp-common/                # 通用结果、异常、锁切面、单号序列与事件
│   ├── erp-security/ erp-system/  # Sa-Token 认证与用户/角色/部门/权限目录
│   ├── erp-product/               # 商品分类、商品资料与精度
│   ├── erp-purchase/              # 供应商、供货关系、采购订单与供应商评分
│   ├── erp-sales/                 # 客户与销售订单、库存预占
│   ├── erp-warehouse/             # 入出库作业、库存余额、流水
│   ├── erp-return/                # 统一采购退货与销售退货
│   ├── erp-dashboard/             # 经营工作台聚合、快照、趋势与排行缓存
│   ├── erp-ai/                    # AI 智能体、三层知识、SQL 子图、沙箱、报告
│   ├── erp-search/                # 公共检索：ES 封装、切片、向量、RRF
│   └── skills/                    # 外部加载的业务技能目录（main / analysis）
├── erp-web/                       # Vue 3 + TypeScript + Vite 前端工程
├── deploy/                        # Docker Compose 编排与环境变量模板
└── docs/                          # 项目文档中心
    ├── architecture/              # 全局系统架构与业务架构
    ├── modules/                   # 业务与 AI 模块唯一主文档目录
    ├── assets/screenshots/        # 首页展示的界面截图
    ├── database/                  # 表结构、关系说明与初始化 SQL
    ├── deployment/                # 本地开发、配置与 Docker 部署文档
    ├── development/               # 前后端工程规范
    ├── testing/                   # 测试说明与集成测试入口
    └── knowledge/                 # AI 知识运行时种子/语料目录（路径勿改）
```

## 开源协议

本项目由维护者原创的代码及其对现有代码所作的原创修改采用 [Apache License 2.0](LICENSE)。第三方内容保留原有版权与许可条款。

AI 模块中引用的 OpenCode 界面样式及其许可见 [OpenCode 来源与版权声明](erp-web/src/modules/ai/LICENSE.opencode)。
