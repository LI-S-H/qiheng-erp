# AI 模块架构

本文按当前 `erp-ai` 源码入口整理。类和工具存在不等于所有配置都已启用，真实模型效果、数据权限和端到端行为需要在目标环境验证。

```mermaid
flowchart LR
    UI[助手页面] --> API[会话与主智能体接口]
    API --> MAIN[MainAgent]
    MAIN --> SQL[SQL 取数工具 / SQL Graph]
    SQL --> GUARD[权限范围与 SQL 校验]
    GUARD --> READ[只读执行器]
    READ --> DB[(MySQL)]
    MAIN --> ANALYSIS[AnalysisAgent]
    ANALYSIS --> DATA[数据集与 Python 分析]
    ANALYSIS --> FORECAST[系统预测服务]
    FORECAST --> PREDICT[预测沙箱]
    MAIN --> REPORT[报告工具与报告流程]
    MAIN --> DRAFT[单据人工确认（HITL）]
    DRAFT --> PURCHASE[采购单确认与业务接口]
    DRAFT --> SALES[销售单确认与业务接口]
    SKILL[外部技能目录与按需加载] -.-> MAIN
    SKILL -.-> ANALYSIS
    API --> STORE[会话、消息、轨迹和产物记录]
    STORE --> EXP[经验提取与合并]
    EXP --> CATALOG[经验目录和检索]
    CATALOG --> MAIN
```

## 代码中的职责

- `MainAgentController`、`AiAssistantController` 和主智能体服务提供会话、任务及流式交互入口；前端页面与 API 在 `erp-web/src/modules/ai/`。
- `SqlQueryTool` 将可信用户上下文和取数需求交给 `SqlGraphService`；相关组件包括 schema 获取、数据范围、SQL 守卫与只读执行器。具体允许的表、字段、SQL 语法和数据范围以代码及配置为准。
- `AnalysisTool`、`AnalysisAgentService` 处理分析任务，可使用数据集、SQL 及 Python 工具；分析产物及文件有独立记录与存储。
- `ForecastAnalysisTool` 以 `forecastDemand` 向分析智能体提供系统内商品、仓库的未来日销量；工具只做可信身份、参数、权限、等待和结果转换，预测算法、历史快照、任务登记与结果复用仍由现有预测服务完成。
- 报告工具、报告流程及 `AiReportController` 负责报告生成、持久化和接口访问。报告结果应保留数据来源及限制，不能把模型结论当成业务事实的自动证明。
- 会话、消息、数据集、分析结果、报告及执行轨迹使用 AI 相关表；文件和容器配置另见[部署说明](../deployment/README.md)。

## 代码包结构

`erp-ai` 按职责收口为 7 个一级包，新代码先判断属于哪一层，再放入对应能力或业务子包：

| 包 | 职责 |
|---|---|
| `api` | HTTP/SSE 入口，按 `assistant`、`main`、`report`、`forecast` 分组 |
| `agent` | 智能体编排：`runtime` 公共运行时，`main` 主智能体，`analysis` 分析智能体，`report` 报告智能体 |
| `business` | 业务单据与业务能力：`conversation`、`order`（采购/销售/退货/确认）、`forecast` |
| `capability` | 可复用能力：`sql`、`dataset`、`python`、`skill`、`experience`、`knowledge` |
| `infrastructure` | 技术基础设施：`config`、`persistence`、`trace`、`cleanup` |
| `shared` | 最底层共享：上下文、常量、文本工具、Schema/Query 模型、知识端口 |
| `bootstrap` | 启动期任务，如定时经验、保留和清理任务 |

依赖方向保持单向：`api` 和 `bootstrap` 可以依赖 `agent`、`business`、`capability`；`agent` 可以依赖 `business`、`capability`；`business` 和 `capability` 依赖 `infrastructure` 与 `shared`；`shared` 不反向依赖上层。订单确认通过 `shared.agent` 的运行恢复端口调用主智能体，避免业务包反向依赖智能体实现。

## 上下文压缩与经验

- 主智能体配置接入上下文压缩。模型调用前，当消息历史超过配置阈值时，压缩钩子保留最近消息，将较早内容生成结构化摘要；摘要失败、截断或格式不合要求时保留原消息。压缩开关、阈值及摘要模型等配置见 `application-ai.yml`。
- 经验定时任务从任务轨迹中提取经验，再按智能体类型合并已发布经验并更新经验目录摘要；配置开关和定时表达式决定任务是否运行。已有经验可通过注入钩子提供目录，并通过检索工具按需查询。
- 经验提取按任务插入；合并阶段在事务内核对快照后物理删除旧经验，再批量写入合并结果并覆盖目录摘要。经验表不保留逻辑删除列，合并结果不记录来源任务编号。
- 经验及目录保存在 `ai_agent_experience`、`ai_agent_experience_summary`；任务轨迹在 `ai_agent_trace`。提供的空库建表文件已包含对应字段和索引，见 [AI 表结构](../database/schema/ai.md)。
- 报告代码包含内容准备、生成、审核和存储；前端报告图表按当前报告契约渲染。其具体输出和效果仍取决于模型、数据及配置。

## 边界与验证

AI 查询与业务写入是不同路径：查询走受控只读 SQL；写操作目前覆盖采购单、销售单和退货单的确认链路，由用户在前端确认后调用对应业务模块接口完成，AI 模块不直接写业务表。业务写操作仍应经过权限、业务服务与必要确认。模型、只读账号、Redis 和 Python 沙箱未正确配置时，相应能力不能视为可用。具体限制、体验、数据隔离和故障恢复均需实际接口与安全测试；参见[当前代码状态](../current-status.md)和[测试资料](../testing/README.md)。

## 模块目标与组成

AI 模块尝试回答业务数据问题，并将取数、分析和报告组织成可追踪的任务。它使用传统业务形成的数据，不能假设模型知道数据库中的全部业务事实，也不能把模型生成的文字当成已核实的数据。

| 组件 | 输入 | 主要职责 | 输出或记录 |
|---|---|---|---|
| 会话与主智能体 | 用户消息、已确认的会话上下文 | 接收任务，组织模型和工具交互 | 消息、流式过程及任务轨迹 |
| SQL 取数 | 业务目标、时间范围、完整性要求及可信用户上下文 | 查询授权结构，生成并校验 SQL，通过只读连接执行 | 数据集引用、查询状态与完整性信息 |
| 分析智能体 | 分析目标、已确认条件及可用数据集 | 协调数据、计算和分析工具 | 结构化分析结果、数据集与分析结果引用 |
| 报告 | 已准备的内容、数据及分析结果 | 生成、审核、保存与展示报告 | 报告记录与相关产物 |
| 上下文与经验 | 会话历史、任务轨迹 | 压缩历史上下文，提取和检索经验 | 摘要、经验记录和目录 |
| 业务技能 | 外部技能目录及参考文件 | 向不同智能体提供任务规划和分析规则 | 按需加载的技能说明和参考资料 |
| 采购单操作 | 用户意图、单据参数或单据 ID | 组织采购单创建、修改、提交、取消的确认与回执；已使用图级人工确认（HITL） | 动作记录、交回模型的结论文本 |
| 销售单操作 | 用户意图、单据参数或单据 ID | 组织销售单创建、修改、提交、取消的确认与回执；已使用图级人工确认（HITL） | 动作记录、交回模型的结论文本 |
| 退货单操作 | 用户意图、退货方向、单据参数或单据 ID | 组织退货单创建、修改、提交、取消的确认与回执；已使用图级人工确认（HITL）；不提供审核和删除 | 动作记录、交回模型的结论文本 |

上表是职责划分，具体任务是否调用某个工具由模型、配置及运行情况决定。AI 不一定适合回答口径不明的问题；时间、范围或对象不足以支持查询时，需要补充条件。

## 会话与主智能体

前端助手页面向后端会话和主智能体接口发起请求；`MainAgentController`、`AiAssistantController` 等负责对应入口，前端代码位于 `erp-web/src/modules/ai/`。主智能体结合会话历史、可信运行上下文和已配置的工具处理任务；流式交互用于展示过程和回答，但一次模型输出不代表数据库或外部工具一定执行成功。

涉及工具调用时，服务端从运行上下文提供用户与会话身份，而不是信任模型自行填写的用户 ID。SQL 图会核对会话归属；数据集、文件及报告访问还需各自的服务端检查。应结合具体实现和目标环境测试其权限行为，不将架构设计等同于完整的安全审计结论。

历史消息按轮次分页：服务端先按 `request_id` 分组取一批轮次，再返回这些轮次的完整消息，避免一次提问的提问、过程和产物被切在两页。前端也以 `request_id` 聚合成轮次渲染，每轮一个助手区块，报告、采购草稿和销售草稿等产物挂在所属轮次下；实时事件与已保存消息按消息标识合并去重，重连后不会重复出现同一轮。

## SQL 取数：从问题到数据集

```mermaid
flowchart TD
    Goal[业务问题与已确认范围] --> Tool[SqlQueryTool]
    Tool --> Context[服务端可信身份与会话归属检查]
    Context --> Graph[SQL Graph 组织取数]
    Graph --> Schema[结构登记与授权范围]
    Schema --> Plan[生成候选 SQL]
    Plan --> Guard[SQL 守卫检查]
    Guard -->|通过| Pool[只读连接池及 SQL 防火墙]
    Guard -->|拒绝| Failure[返回限制或失败信息]
    Pool --> Execute[执行并检查数量 / 超时]
    Execute --> Dataset[数据集与完整性状态]
    Dataset --> Agent[后续分析或回答]
```

图示为职责顺序，不限定图内部每个节点的精确执行次数。[`SqlQueryTool`](../../erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/capability/sql/SqlQueryTool.java) 接收业务目标和数据需求；范围会实质影响结论时应先确认，单次调用提交一个查询需求。工具上下文提供用户、会话等可信信息，`SqlGraphService` 校验会话归属并启动独立查询。

取数要求区分完整范围和有限数量，例如“查询某时间段全部记录”与“列出前 10 条”具有不同语义。查询结果通过数据集引用及状态交给后续步骤；`PARTIAL` 或 `NEED_INFO` 代表需要处理限制或补充条件，不能直接表述成完整结果。

### SQL 约束与执行防线

| 环节 | 代码中的职责 | 需要注意 |
|---|---|---|
| 结构与权限 | 获取结构信息并结合授权快照、数据范围处理 | 可用的表、字段及范围随配置、角色和实现变化 |
| SQL 守卫 | 检查语句形态、表列授权、软删除条件、数量限制及分页前提等 | 包含单条 `SELECT` 检查，拒绝 `SELECT *` 等不允许形态；细节以实现为准 |
| 连接池防火墙 | 使用专用只读连接池及 Druid Wall 过滤危险语句形态 | 数据库账号本身也应配置为只读，不能只依靠模型遵守提示 |
| 查询执行 | 根据查询类型选择限量、游标分页或读取至总上限 | 超时、最大行数和最大页数可能导致失败或结果不完整 |
| 查询任务 | 有界工作线程和队列，超时后请求取消 | 资源限制和取消不能保证所有外部调用立即终止 |

例如用户问“过去一个月销量最高的 10 个商品”，系统需要明确时间及销量口径，在授权范围内组织查询并返回限量结果。若问“过去一个月所有销售明细”，则需要考虑完整结果的行数限制；数据被截断时，不能将部分数据当成完整汇总。

相关源码：[SQL 图服务](../../erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/capability/sql/SqlGraphService.java)、[SQL 守卫](../../erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/capability/sql/DruidSqlGuard.java)、[只读连接池](../../erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/capability/sql/ReadOnlySqlPool.java)、[查询执行器](../../erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/capability/sql/ReadOnlySqlExecutor.java)。

## 业务技能加载与扩展

业务技能是供智能体读取的任务方法和规则，**不是直接执行数据库操作的程序模块**。例如主智能体可以使用补货技能梳理问题、确认需求和交办分析，分析智能体再结合技能中的计算口径调用取数和分析工具；是否选用技能、实际执行及结果质量依赖模型、配置、工具和数据。

```text
技能根目录/
├── shared/                 # 两类智能体共享，可为空或不存在
├── main/<技能名>/SKILL.md # 主智能体：问题判断和规划
└── analysis/<技能名>/     # 分析智能体：取数及计算步骤
    ├── SKILL.md
    └── references/        # 可选的 Markdown 参考资料
```

| 分组 | 可见范围 | 典型职责 |
|---|---|---|
| `shared` | 主智能体与分析智能体 | 两者共用的技能 |
| `main` | 主智能体 | 判断问题类型、确认业务条件、交办任务和解释结论 |
| `analysis` | 分析智能体 | 选择数据与计算方法、检查计算结果和说明限制 |

当前代码将 `shared` 与对应专属分组合并；如果同一个智能体可见的分组出现同名技能，按注册顺序优先使用 `shared`。`main` 与 `analysis` 中同名技能分别用于不同智能体。每轮模型调用前，`SkillIndexInterceptor` 将技能名称和说明追加到本次系统消息；模型按需调用 `read_skill` 读取正文，参考资料则通过 `readSkillFile` 读取。支持文件限制为技能目录内的 Markdown 相对路径，并设有单次读取大小限制。

当前仓库中的技能目录如下，未来新增技能时应以目录和实际加载结果为准：

| 技能名 | 主智能体侧 | 分析侧 |
|---|---|---|
| `demand` | 明确预测用途、范围和口径 | 调用 `forecastDemand`；解释方法、区间与回测 |
| `inventory-health` | 拆分周转、结构、库存风险等问题 | 库存健康指标及数据限制 |
| `inventory-policy` | 确定补货策略问题与适用场景 | 安全库存、再订货点等参数计算 |
| `replenishment` | 识别当前或未来缺口并组织分析 | 可用量、滚动余额和补货缺口计算 |
| `purchase` | 规划已确认缺口后的采购执行 | 起订量、包装、货值、预算及到货计算 |
| `supplier-selection` | 明确采购定位及选择标准 | 候选筛选、评分引用与比较分析 |
| `transfer` | 判断跨仓调拨是否优于采购或清仓 | 调拨量、在途与目标仓缺口计算 |
| `clearance` | 判断积压处置方式与优先级 | 库龄、占用与清仓效果测算 |
| `promotion` | 判断促销适用范围与目标 | 促销供给上限与毛利测算 |
| `returns` | 识别退货原因与影响范围 | 退货率、损耗与责任归属计算 |
| `fulfillment` | 识别交付风险与紧急程度 | 待发订单与可发量匹配 |
| `purchase-order` | 创建、编辑、提交和取消采购单的操作指导 | — |
| `sales-order` | 创建、编辑、提交和取消销售单的操作指导 | — |

`purchase-order` 和 `sales-order` 只在主智能体侧使用，负责判断该调用哪个单据工具、调用前的状态条件和各动作回执的处理，不参与取数和计算。销售单提交会锁定可用库存，进度查询按 `sales_order`、`sales_order_item` 和 `outbound_bill` 的状态解释。

技能中的算法是智能体使用的指导和口径，不表示所有指标都由固定服务预先计算，也不表示目标环境已经完成端到端验证。特别是库存健康技能将最近入库天数作为估算参考，不能当作真实批次库龄；补货规划技能也不等于已完成独立补货功能或自动下单。

### 目录配置和刷新

技能从外部文件系统读取，不打包进 JAR。配置项为 `erp.ai.skills.dir` 和 `erp.ai.skills.refresh-ms`，环境变量分别为 `ERP_AI_SKILLS_DIR` 和 `ERP_AI_SKILLS_REFRESH_MS`；默认目录是相对于应用工作目录的 `./skills`，默认检查间隔为 30 秒。启用 AI 模型相关配置后，注册表按 `shared`、`main`、`analysis` 分组加载；定时刷新以文件修改时间和大小判断是否变化，变化后重载相应分组。

新技能需放在对应分组的独立目录中，提供包含 `name`、`description` 的 `SKILL.md`；技能名需与目录名一致，使用小写字母、数字和连字符。支持文件放在该技能目录内，以符合读取规则的相对路径引用。修改后应查看加载日志，并在实际模型任务中验证匹配、加载及分析结果；文件存在或刷新日志出现并不证明模型必然调用。

从 `erp-server` 目录启动时，默认 `./skills` 指向仓库的 `erp-server/skills`。Docker 运行镜像工作目录为 `/app`，Compose 将服务器技能目录只读挂载到 `/app/skills`；首次使用前需初始化服务器目录。目录、权限及手动部署步骤见 [Linux Docker 部署](../deployment/docker.md)。

源码：[技能装配](../../erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/capability/skill/config/SkillConfiguration.java)、[分组注册表](../../erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/capability/skill/GroupSkillRegistry.java)、[技能索引](../../erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/capability/skill/SkillIndexInterceptor.java)、[支持文件读取](../../erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/capability/skill/ReadSkillFileTool.java)、[定时刷新](../../erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/bootstrap/job/SkillRefreshJob.java)。

## 采购单、销售单与退货单操作与写操作

主智能体通过四个工具操作采购单：`prepare_purchase_order_draft` 创建、`update_purchase_order_draft` 修改、`submit_purchase_order` 提交审核、`cancel_purchase_order` 取消。采购单和销售单都使用图级人工确认（HITL）：工具只声明参数结构，图在工具执行前中断，前端显示待确认卡片，用户处置后先调业务接口，再把回执写回检查点恢复执行。

工具分两类：

- 创建和编辑带业务参数（供应商、仓库、预计到货、备注、明细；编辑额外带采购单 ID），处置有四种：直接确认、修改后确认、用户驳回、系统拒绝。编辑也必须带齐供应商、仓库和完整明细，日期、备注、单价可以省略；确认卡片只用单据详情做展示底稿，不替工具补必填参数。
- 提交和取消只带采购单 ID（取消额外带原因），处置有三种：同意、暂不执行、系统拒绝。

写动作按采购单状态约束，与后端服务一致：

| 状态 | 编辑 | 提交 | 取消 |
|---|---|---|---|
| 草稿 | 允许 | 允许 | 允许 |
| 待审核 | 允许（到货日期必填） | 不允许 | 允许 |
| 待入库（无入库事实） | 不允许 | 不允许 | 允许 |
| 部分入库 / 已入库 | 不允许 | 不允许 | 不允许 |
| 已取消 | 不允许 | 不允许 | 幂等 |

创建、编辑、提交、取消都由前端携带当前登录用户令牌调用采购模块接口，AI 模块不直接写业务表，也不重复实现价格、精度与供货关系校验。提交失败时前端把当前单据参数一并回传，模型据此判断是参数问题还是业务规则问题：参数问题给修复建议，用户确认后走编辑修改、重新提交；规则问题不靠改参数绕过。

工具把结果整理成结论文本交回模型：先给动作结论和单号，修改再附最终参数与变化字段，驳回附原因，失败附错误和被拒参数或当前单据。每个动作在会话消息里保存一条轻量记录，只含动作、状态、单号、采购单 ID 和结果说明；前端按轮次展示，同一轮同一单只显示最后一条。

销售单走与采购单完全对称的四个工具：`prepare_sales_order_draft` 创建、`update_sales_order_draft` 修改、`submit_sales_order` 提交审核、`cancel_sales_order` 取消，确认卡片、事件通道和回执结构与采购单一致。差别在业务口径：客户与出库仓库替代供应商与入库仓库，销售单价必填，提交时后端校验可用库存 `warehouse_stock.stock_qty - locked_qty` 并锁定，取消会释放已锁定库存。销售单状态约束与采购单同构：草稿可编辑提交取消、待审核可编辑（发货日期必填）与取消、待出库且无出库事实可取消、部分出库或已出库不可再操作。

采购单和销售单的等待状态都保存在图检查点（Redis），服务重启后可从检查点恢复；不再有工具内阻塞等待。两种单据都受采购、销售模块的权限、状态机与校验约束，AI 侧的确认流程只解决“不让模型直接产生订单”的问题，不等同于额外的业务授权或审批。

订单工具在进入 HITL 之前还会校验当前用户的业务权限：销售创建/修改需要 `sales:create`，提交/取消需要 `sales:manage`；采购对应 `purchase:create` / `purchase:manage`；退货按方向选择对应模块的创建或管理权限。缺少权限时只追加一条 forbidden 工具结果并返回模型节点，不生成确认卡，由模型向用户说明或改用其他有权限的操作。

会话列表会回填 `awaitingUser`：最近一轮的 `run_status` 为 `WAITING_USER` 时返回 `true`，用于刷新后继续提示“待补充信息或待确认单据”；该状态只表示最近一轮停在人工处理，不代表未读。

SSE 客户端断开（`AsyncRequestNotUsableException`、broken pipe）只记录 DEBUG 日志，不写入 `system_exception`；`/runtime` 查询不存在的会话返回业务错误 `10002`，不按系统异常上报。

退货单复用同一套四个工具和图级人工确认：`prepare_return_order_draft` 创建、`update_return_order_draft` 修改、`submit_return_order` 提交审核、`cancel_return_order` 取消。工具只声明参数，业务写入仍由前端调用统一退货接口完成。AI 不提供审核和删除；审核会生成退货入库/出库工作单，必须由人在退货管理页操作。来源单和退货仓库创建后不可修改，选错时取消或删除后重新创建。销售退货可退数量按来源已出库量减其他有效退货单占用；采购退货还受原仓可用库存限制。编辑退货单时查询可退数量必须排除当前退货单自身占用。

### 单据人工确认链路（HITL）

```mermaid
sequenceDiagram
    participant U as 用户
    participant F as 前端确认页
    participant G as 主智能体图
    participant B as 采购/销售业务接口
    participant M as ai_message
    U->>G: 发起创建/修改/提交/取消
    G->>G: 工具执行前中断（检查点停在 HITL 节点）
    G->>M: 写 TOOL_CALL（waiting）
    G-->>F: SSE 待确认事件（callId + 参数）
    F-->>U: 显示确认卡片
    U->>F: 确认 / 编辑后确认 / 驳回
    F->>B: 调采购/销售模块接口写业务单据
    B-->>F: 单据结果
    F->>G: POST resolve（callId + 回执）
    G->>G: 锁内校验检查点与 callId
    G->>M: 写 TOOL_RESULT（callId + 结果）
    G->>G: 写 ToolResponseMessage 并恢复图
    G-->>F: 后续模型回复
```

- 检查点里的 `ToolResponseMessage` 只给模型继续推理；`ai_message` 里的 `TOOL_RESULT` 只给会话历史展示，两者按 `callId` 对应。
- 工具的 `@Tool` 方法只声明参数结构，正常路径不会执行方法体；参数校验由工具描述、技能、确认页和后端业务接口承担。追问参数在 HITL 之前由专门 Hook 预校验，详见下节。
- 前端确认成功后按 `callId` 结束“等待用户确认”提示；历史加载到 `TOOL_RESULT` 后由历史记录接管。接口失败时保留等待状态并显示原因。
- 同一 `callId` 重复提交会因检查点已推进而返回“确认已失效”；业务单据已由前端接口创建，重试只补写回执，不会重复执行销售业务。
- 消息层使用 `ORDER_TOOL` 承载采购和销售确认的 `TOOL_CALL` / `TOOL_RESULT`；采购更早的历史记录仍使用 `PURCHASE_ORDER`，继续兼容展示。

### 追问链路（HITL）

`ask_user` 也已从工具内阻塞迁移到图级人工确认。工具只声明问题参数，图在工具执行前中断并保存检查点；用户答案通过检查点写回后恢复运行，因此刷新页面或服务重启都不会丢失尚未回答的问题。

```mermaid
flowchart TD
    A["模型返回 ask_user 工具调用"] --> V["AskUserValidationHook 校验 questions"]
    V -->|"合法"| H["HITL 中断并保存检查点"]
    V -->|"非法 1-3 次"| R["追加错误 ToolResponseMessage 回模型"]
    V -->|"非法第 4 次"| T["错误回执 + 最终说明 + 跳转 END"]
    H --> Q["SSE question 事件 + TOOL_CALL"]
    Q --> F["前端追问表单"]
    F -->|"提交答案"| C["POST /questions/{id}/answer"]
    C --> K["校验检查点与答案"]
    K -->|"失败"| E["返回中文错误，卡片保留"]
    K -->|"成功"| W["写 ToolResponseMessage 并恢复运行"]
```

- `AskUserValidationHook` 是 `AFTER_MODEL` Hook，`order` 高于 HITL，按倒序执行先于 HITL。参数非法时追加字段级错误 `ToolResponseMessage`，HITL 不再中断，模型继续修正；该次 assistant 文字也不进入可见消息。
- 连续 3 次非法后第 4 次终止：追加错误回执、给用户的最终说明，并通过 `jump_to=end`（`canJumpTo` 已声明）结束；运行状态记为失败，但最终说明保存到 `ai_message`。
- 非法尝试的 `TOOL_CALL` / `TOOL_RESULT` 不写用户可见消息，只写 `ai_agent_trace`；校验通过的问答正常展示。
- 答案提交失败时检查点不推进，修正后可再次提交；重复提交已成功的答案返回“确认已失效”。
- 前端在追问期间保留主输入框位置但禁止输入，鼠标显示禁止状态；问题未答完时“下一步/提交回答”禁用，回车提交同样被拦截。

## 分析智能体与 Python 工具

[`AnalysisTool`](../../erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/agent/analysis/AnalysisTool.java) 将一个分析目标、已确认的业务条件及可能存在的数据集引用交给分析服务。工具从服务端运行上下文取得可信身份和过程通道；分析智能体可按任务需要使用数据集、SQL 和 Python 相关工具，不要求主智能体先重复查询同一份数据。

[`forecastDemand`](../../erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/business/forecast/tool/ForecastAnalysisTool.java) 是分析智能体使用的系统预测工具：一次最多 12 个预测项，支持多个商品、仓库和算法，日粒度 1–90 天。工具调用现有预测服务并复用任务与结果，不直接调用沙箱，也不自行实现算法。返回逐项预测、95% 近似参考区间、回测和限制；区间为空表示不可用，不是零值。工具等待默认 300 秒，超时只结束本次等待，任务继续执行，重试按计算指纹复用。历史末尾缺少已确认销售出库时，结果会通过 `note` 提示预测按零处理、可能低估需求。权限沿用工作台或分析入口的现有组合，不另建预测权限。

分析结果包括任务完成情况、摘要及相关数据集或分析结果引用；分析文件和结果有相应记录。结果是否能支撑结论取决于数据范围、是否截断、统计口径与执行结果。Python 沙箱、文件路径和容器等运行配置需要单独准备，入口存在并不等于沙箱在当前环境可用。

例如分析某段时间的采购趋势时，需要先确定日期范围、订单状态和金额口径，再确认数据集是否完整；若数据不足或查询失败，报告应表达限制，不能补造缺失的数据。

## 报告和产物

报告代码将数据准备、生成、审核和保存作为不同阶段处理，`AiReportController` 提供报告访问入口，前端按报告契约展示内容与图表。报告可基于已有数据与分析结果，但它不自动证明模型推断正确：需要核对数据来源、时间范围、单位和可解释性。

会话、消息、数据集、分析结果、报告和执行轨迹使用 AI 相关数据库表；文件类产物还依赖配置的文件存储与运行环境。详细字段见 [AI 表结构](../database/schema/ai.md)，部署相关配置见[部署说明](../deployment/README.md)。

## 上下文压缩

长会话会增加模型输入；主智能体配置接入压缩钩子，当历史超过配置阈值时，尝试将较早消息归纳为结构化摘要，同时保留最近消息。若摘要失败、被截断或格式不符合要求，则保留原消息，避免把失败的摘要作为可靠上下文。

压缩的开关、触发阈值和摘要模型以 `application-ai.yml` 及实际配置为准。压缩并不意味着信息绝不会丢失；需要用户确认的日期、对象及统计口径仍应在分析中明确。

## 经验提取与检索

经验功能从任务轨迹提取内容，随后按智能体类型合并已发布经验并更新经验目录摘要；已有经验可通过注入钩子提供目录，由检索工具按需查询。经验和目录分别使用 `ai_agent_experience`、`ai_agent_experience_summary`，任务轨迹使用 `ai_agent_trace`。

提取阶段按任务插入经验并记录 `source_task_id`；合并阶段在事务内锁定并核对当前有效集，物理删除旧经验后批量插入合并结果。经验表不使用逻辑删除，合并结果也不记录来源任务编号，因此经验编号会在每次合并后变化。

[`AiExperienceJob`](../../erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/bootstrap/job/AiExperienceJob.java) 的运行受开关和定时配置控制，代码中的默认调度表达式可由配置覆盖。经验是一种辅助上下文，不能取代当前数据库、权限或业务规则的实时检查。

## 验证与排查路径

| 现象 | 优先检查 | 不能据此推断 |
|---|---|---|
| 助手入口不可用 | 后端配置、模型启用状态、会话接口和网络 | 不能仅凭页面加载推断模型可用 |
| 查询被拒绝 | 当前身份、会话归属、授权结构、SQL 守卫和只读连接配置 | 不能简单放宽权限或把拒绝改为忽略 |
| 查询超时或数据不完整 | 时间范围、执行上限、分页及结果状态 | 不能把部分结果当作全量数据 |
| 分析或报告失败 | 模型、数据集归属、Python 沙箱、文件存储和具体错误 | 不能仅凭取数成功推断分析和报告成功 |
| 经验没有更新 | 调度开关、运行记录、轨迹及经验数据 | 定时任务存在不代表已经执行成功 |

相关测试入口见[测试资料](../testing/README.md)。真实模型、权限、隔离、故障与端到端结果均需在目标测试环境单独核验。
