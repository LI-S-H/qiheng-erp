# 指标语义层

[项目首页](../../../../README.md) / [模块总览](../../README.md) / [AI 智能体](../README.md) / [知识增强层](README.md) / 指标语义层

## 模块概述

指标语义层定义企业业务指标的**名称、业务含义、计算公式、单位、业务依赖、数据来源和取数限制**。它的任务是让模型理解“怎么算”和“能不能算”，而不是直接提供某个时点的库存或销售额数值——数值必须由 SQL 查询或业务服务实时取得。

**原句先查，模型决定是否继续。** 指标层把原句 BM25 与本地 4B 的判断、提取并行执行，不使用向量检索。只有明确判定为纯操作或无新增数据需求，才丢弃原句候选。提取不到标准指标名时，原句仍能找回口径。

## 数据建模与 MySQL / ES 职责

### 权威数据：MySQL `ai_metric`

MySQL 的 `ai_metric` 表是唯一权威来源（种子数据见 `docs/database/init/04-ai-metric-seed.sql`），保存指标编码/ID、名称、别名、关键词、业务描述、公式文本、单位、依赖定义、适用模块 `moduleCode`、启用状态 `status` 和版本号 `version`。

种子目录共 55 个指标（54 个启用）。其中库存周转率（ID `1001`）保留为停用草案——**指标存在于种子或数据库、指标启用、指标被检索命中、指标最终被注入模型，是四个独立状态**，不能把停用草案当成已生效的企业口径。

### 检索投影：Elasticsearch `ai_metric`

ES 索引别名默认为 `ai_metric`（物理索引形如 `ai_metric_v<时间戳>_<序号>`），只投影检索、权限过滤和版本判断所需的字段（见 `application-ai.yml` 白名单）：

`id`、`name`、`name.keyword`、`aliases`、`aliases.keyword`、`keywords`、`description`、`moduleCode`、`status`、`version`。

正文长公式和完整依赖配置以 MySQL 为准，ES 命中后必须回表换取完整 `MetricDefinition`。

### 文档生成与同步机制

`MetricIndexService` 负责 MySQL 到 ES 的投影同步：

- **初始化与启动同步**：`metric.startup-sync` 默认 `true`。启动时检查别名与映射，必要时执行全量重建：创建新的时间戳物理索引 → 批量写入 → 核对文档数量（不一致则删除新临时索引、保留旧索引并记录失败）→ 原子 `switchAlias` 切到新索引并刷新 → 删除旧物理索引。如果 ES 里存在与别名同名的普通实体索引（非别名），拒绝覆盖以防误删数据。
- **日常增量同步**：指标保存后按 ID 集合执行 `syncByIds`，批量对比并写入变更文档、删除已删除文档。**指标被停用时走删除投影路径（从 ES 删除该文档）**，让检索端从源头少碰停用项；即使 ES 尚未删掉，检索过滤和 MySQL 回表仍会二次拦截。
- **失败重试**：增量批量写入/删除或重建失败会记录失败项与最后一次动作类型（`lastActionFailure`），`retryFailed` 根据失败类型决定重跑全量重建还是按 ID 重试。

## 一轮前置检索流程

```mermaid
flowchart TB
    Q["本轮问题与历史"] --> Check{"有模块权限？"}
    Check -->|无| Skip["跳过并提示权限"]
    Check -->|有| R1["原句 BM25<br/>字段权重 5/4/3/1"]
    Check -->|有| Ex["本地模型并行提取<br/>指标名与扩展词"]
    Ex --> Gate{"需要指标知识？"}
    Gate -->|明确不需要| Keep["保留已复核的知识"]
    Gate -->|需要且有名称| E1["名称精确检索<br/>name/aliases.keyword"]
    Gate -->|需要且有扩展词| E2["扩展词 BM25 检索"]

    R1 --> Raw["原句候选"]
    Gate -->|需要或判断异常| Raw
    Raw & E1 & E2 --> M["按指标 ID 合并候选<br/>保留各路排名"]
    M --> S["本地 4B 五档评分<br/>P3 · 每批 10 条"]
    S --> F["检索 30% + 模型 70%<br/>≥0.70 取前 6 条"]
    F --> V["去重后不递补<br/>核对版本与权限"]

    style M fill:#eef2ff,stroke:#657ec8
    style V fill:#e3f4ee,stroke:#31795e
```

### 1. 并行原句检索与模型提取

`retrieveParallel` 用虚拟线程并发执行两条分支，共用本轮统一截止点 `MetricDeadline`（默认准备总预算 `prepare-timeout-ms: 5000` ms）：

- **分支 A：原句 BM25（`RAW_BM25`）**：直接用用户原始问题查询 ES，不等模型提取结果。BM25 字段权重为 `name: 5`、`aliases: 4`、`keywords: 3`、`description: 1`，过滤 `status = 1`，每路取 `retrieval-top-k: 10` 条。
- **分支 B：指标提取（`OllamaMetricExtractor`）**：先从授权范围内的指标名称集合挑选名称提示（`name-hint-limit: 30`，结合当前已注入指标与问题相关性选择），连同问题和必要的追问历史交给本地模型提取结构化结果（`needRetrieval` 布尔判断 + `metrics` 指标名列表 + `keywords` 扩展关键词列表，默认最多 `max-terms: 4` 个词，单词长上限 32 字符，模型调用超时 `timeout-ms: 15000`）。
  - **什么时候带历史消歧**：通过正则 `FOLLOW_UP_CUE` 判断问题是否含“那、这个、换成、再看、继续、同一口径”等明显追问信号；命中时取最近 `history-turns: 3` 轮已完成对话辅助指代消解，纯新问题不盲目塞历史。

两路都受统一预算保护：检索阶段必须为后面的模型评分预留 `SCORE_RESERVE_MS = 1500` ms；超时后取消未完成的 Future 并记录降级警告，而不是无限等待。

### 2. 精确与扩展检索

提取成功后，`expand` 把提取结果转换为最多两条 ES 检索请求（通过 `multiSearch` 一次批量发送）：

- **精确匹配 `EXACT_NAME`**：当提取出的 `metrics` 名称非空时，用 `terms` 精确查询 `name.keyword` 和 `aliases.keyword`（权重 `exact-weight: 0.3`）。命中后在 RRF 中按**第 1 名（rank = 1）**处理。
- **扩展关键词 `EXPANDED_KEYWORDS`**：当 `keywords` 非空时，将多个关键词用空格拼接成查询串走 BM25 扩展检索（权重 `expanded-weight: 0.2`）。
- [M1 v3 提示词](../../../../erp-server/erp-ai/src/main/resources/prompts/metric-query.md)要求明确返回布尔值和两个数组。`true` 加空词表只走原句召回。`false` 必须同时返回两个空数组，此时不扩展、不评分、不新增，保留已通过权限与版本复核的指标。显式调用 `search_metric_knowledge` 仍可按原句搜索。

### 3. 融合、评分、TopK 与回表核验

检索权重（指标默认）：

- 归一化 RRF 平滑常数 `k = 5`，三路权重为原句 `0.5`、精确 `0.3`、扩展 `0.2`。
- 模型五档评分每批 `rerank-batch-size: 10` 条，使用指标专用提示词 `prompts/metric-rerank.md`（P3），解析时校验分值范围合法性；失败最多重试 `rerank-attempts: 2` 次。
- 综合分计算：`综合分 = 0.3 × 归一化RRF分 + 0.7 × 模型五档分`（`retrieval-weight: 0.3`，模型占大头）。
- 先按绝对阈值 **`≥ 0.70`** 过滤并降序截取 **`TopK = 6`**，**然后**再剔除会话中已展示的同版本指标（重命中记入 `rehitIds`）。这意味着如果前 6 名里有 3 个已在上下文里，本轮只新增剩余 3 个，第 7 名不会递补进来。为什么这样设计见[检索与排序](retrieval.md#为什么先截-topk-再去重不递补)。

TopK 之后还要执行两道**回表与权限核验**：

1. **数据库权威复核**：`mapper.selectAnyByIds` 读取当前行，要求记录存在、未逻辑删除、处于启用状态，且 MySQL 当前 `version` 与 ES 投影携带的版本一致（不一致说明索引滞后，拒绝注入旧口径）。
2. **权限复核**：一方面检查指标 `moduleCode` 是否在当前用户 `DataScope` 模块集合内（管理员 `admin` 跳过模块限制）；另一方面当 `metric.table-only-authorization`（默认 `true`）开启时，指标公式依赖的底层物理表还必须在 `SchemaProvider` 提供的授权表快照目录内，防止“有报表菜单权限但无底层明细表权限”的用户通过公式反推越权数据。

## 会话状态、注入与主动工具

- **会话 Map**：前置增强结果写入 `metricContext`（运行时 `MetricKnowledgeRuntime` 携带的 ID → `MetricDefinition` 映射）。跨轮恢复时执行 `revalidate`：重新查库确认启用、权限和版本；如果某指标版本已变则替换为新版本，已停用/删权限的指标不再注入。若复核服务本身故障，`revalidate` 返回失败并提示“暂时无法核实会话中的指标状态，本轮未使用历史指标”，**不把空结果写回覆盖检查点**。
- **预算准入**：`MetricKnowledgeAssembler` 按排序后的准入顺序尝试加入 Map，软预算 `context-max-tokens: 12000`、宽限 `context-overflow-tokens: 256`（硬上限 12,256 Token）。未放下的指标进入省略提示，System 中输出“以下指标已检索到但由于上下文达到上限未提供完整正文……如需查看请调用 `search_metric_knowledge` 输入对应 ID”。同版本已提示过的省略项由 `KnowledgeOmissionState` 去重，避免每轮重复打印。
- **按角色渲染**：`MetricKnowledgeRenderer` 为 `AGENT_MAIN`、`AGENT_ANALYSIS`、`AGENT_SQL` 生成不同详略的文本（主视图不展开物理取数 SQL，分析与 SQL 视图展开公式和依赖表获取方式，详见[知识增强层注入范围表](README.md#不同智能体的注入范围与字段投影)）。内容安全过滤由 `MetricContentGuard` 辅助完成，控制无权展开的物理引用不泄漏。
- **主动工具 `search_metric_knowledge`**：
  - 支持三种输入：自然语言问题（走上述检索+评分流程，但不返回会话已展示版本）、指标名称、或直接传数字 ID。
  - 传数字 ID 时跳过检索和模型评分，直接回表检查存在性、启用状态与模块权限后返回，响应快且确定。
  - 工具使用 `visibleVersions`（**调用方智能体实际能看到**的同版本知识集合）做去重——主智能体可见不代表分析智能体当前消息里可见，因此按调用方隔离去重。工具返回只进入调用方的消息流，不修改三层共享 Map。

## 异常与降级矩阵

- **用户无任何业务模块权限（`DataScope` 为空）**：直接跳过并提示权限“当前用户权限不支持完成这项查询”，不返回全量指标兜底（代码行为与模型可见提示）
- **授权 Schema 快照获取失败**：返回空新指标并记录未核验提示，不猜测可用表（代码行为与模型可见提示）
- **提取失败、检索阶段超时或协议冲突**：在总预算允许时沿用原句 BM25。缺少判断字段、类型错误或跳过时仍给出词项均视为协议错误。
- **原句 BM25 失败，提取和扩展正常**：原句标记 `failed`，从 `routeWeights` 分母中剔除原句权重 0.5，只用扩展路径权重归一化 RRF（例如仅扩展路命中第 1 名时检索分仍为 1）（代码行为与模型可见提示）
- **扩展批量检索失败或部分路由失败**：失败路由不计入 RRF 权重分母，成功路由继续；整体仍有成功路径时不中断本轮（代码行为与模型可见提示）
- **模型五档评分全部失败**：前置路径返回“未能核实所需指标口径”提示，**本轮不注入新的未评分指标**；工具路径返回 `unavailable` 告知模型重排服务不可用，而不是返回“无匹配指标”（代码行为与模型可见提示）
- **整层准备超过 5 秒截止点**：外层 `CompletableFuture.get(remaining)` 超时即 `cancel(true)`，返回超时结果并提示“指标知识准备超时”，不把部分未核验内容写进上下文（代码行为与模型可见提示）
- **历史知识复核（revalidate）查询异常**：本轮不使用历史指标并给出提示，但**保留检查点原值不用空 Map 覆盖**，下一轮服务恢复后仍可重新核实（代码行为与模型可见提示）
- **回表发现候选停用/版本滞后/表权限不足**：该候选记入 `invalidIds` 并剔除，不注入正文；必要时以警告提示部分指标未能核实（代码行为与模型可见提示）

## 实现参考

- 核心服务：`erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/capability/knowledge/metric/MetricKnowledgeService.java`
- 索引同步与内容守卫：同目录 `MetricIndexService.java`、`MetricContentGuard.java`、`OllamaMetricExtractor.java`
- 渲染与预算：`agent/knowledge/renderer/MetricKnowledgeRenderer.java`、`agent/knowledge/budget/MetricKnowledgeAssembler.java`
- 工具：`agent/knowledge/tool/SearchMetricKnowledgeTool.java`
- 配置与种子：`application-ai.yml`（`erp.ai.metric`）、`docs/database/init/04-ai-metric-seed.sql`
