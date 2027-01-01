# 领域知识层

[项目首页](../../../../README.md) / [模块总览](../../README.md) / [AI 智能体](../README.md) / [知识增强层](README.md) / 领域知识层

## 模块概述

领域知识层解释业务现象背后的**原因、机制、条件与风险**。例如指标语义层告诉模型“可用库存 = 账面库存 − 锁定库存”，领域知识则解释“为什么账面有 100 件却不能承诺 80 件”（其他订单预占、退货占用、跨仓不能直接相加、断货导致历史销量低估真实需求等）。

业务规则长文若直接按固定字数截断，经常会出现“召回了一句结论，却丢掉了下半句的限制条件”。领域层为此采用了**一层父子块结构 + 语义窗口切片 + 子块命中后按覆盖率升级父块**的方案。

## 数据建模与存储职责

- **MySQL（权威）**
  - **表 / 索引**：`ai_domain_document`
  - **保存内容**：文档 `sourceKey`、标题、业务域 `domain`、原文 `content`、全文 Hash `contentHash`、版本 `version`、启停状态 `status`、删除标记、Embedding 模型名、同步状态
  - **角色**：原始文档与同步状态的唯一事实来源
- **MySQL（权威）**（角色：切片结构与块级版本的权威存储）
  - **表 / 索引**：`ai_domain_chunk`
  - **保存内容**：文档 ID、父块 `parentId`（父块自身的 `parentId` 为空）、块正文、块 Hash、Token 数、检索序号、是否可独立检索标记、Embedding 模型、同步状态
- **Elasticsearch（投影）**
  - **表 / 索引**：别名 `ai_domain_knowledge`
  - **保存内容**：`chunkId`、`documentId`、`parentId`、`content`、`contentHash`、`domain`、`status`、`embeddingModel`、`embedding`（1024 维 `dense_vector`，cosine 相似度）
  - **角色**：BM25 关键词检索 + kNN 向量检索

要点：

- ES 只保存检索投影，**检索结果必须回查 MySQL 校验状态与版本后才能注入模型**。
- 只有**正文 `content`**参与向量编码和 BM25 检索，标题路径不计入向量覆盖率——避免长标题里的多个词“带偏”正文语义相似度。
- 父子结构在检索层只有一层：子块 `parentId` 指向父块，父块不再往祖先层级无限上溯，注入时不需要把整个祖先目录全部塞进上下文。

## 从 Markdown 到父子块（切片算法）

切片能力由 `erp-search` 的 `MarkdownStructureParser`、`HierarchicalChunker` 和 `SemanticChunker` 提供，策略标识 `domain-v1`：

1. **CommonMark AST 解析**：按标题层级切分章节，同时识别段落、列表、表格和代码块。表格保留表头语境，代码块保留结构完整性。
2. **确定唯一检索父块**：按主题章节确定父块，父块 Token 上限 `parent-max-tokens: 2000`；章节超长或主题跨度大时继续按下级主题拆父块。标题下的直属正文（位于第一个子标题之前的段落）也会保留，不因没有子标题包裹而漏掉。
3. **生成子块**：独立成意的短知识点单独成块；长正文按子块上限 `child-max-tokens: 512` 切片，采用语义边界切分：
   - 在候选切点处观察左右各 `semantic-window-size: 2` 句的窗口，计算语义变化强度，**优先在局部语义距离峰值处切开**，减少把同一句话前后条件拆到两块的概率；
   - 相邻子块之间保留最多 `overlap-max-tokens: 64` Token 的重叠保护，缓解边界处的上下文断裂。
4. **标记可检索性**：父块自身也可以作为检索目标，但部分只起容器作用的父块标记为非独立检索，命中子块后才按规则聚合或升级展示。

## 文档同步与向量复用机制

导入与同步由 `DomainDocumentService` 和 `DomainIndexService` 协作完成，采用“**MySQL 事务先提交块状态 → 异步/随后同步 ES 投影 → 对账校验**”模式：

```mermaid
flowchart TB
    MD["Markdown 解析与父子切片"] --> H["计算全文与块级 Hash"]
    H --> Doc{"按 sourceKey 比对"}

    Doc -->|未变更| Skip["整篇跳过"]
    Doc -->|新文档| New["新建文档与块"]
    Doc -->|有变更| Match["按 Hash 与出现次序匹配块"]
    Match --> Vec{"块正文是否变化？"}
    Vec -->|否| Reuse["复用已有向量"]
    Vec -->|是| Emb["Ollama 编码新向量"]

    Skip & New & Reuse & Emb --> DB[("MySQL 事务写入版本与状态")]

    DB --> Sync["对比 ES 差异批量写入<br/>新增/更新/删除并 refresh"]
    Sync --> Rec["逐块对账 Hash、状态与向量<br/>首次不一致自动再修一次"]
    Rec --> OK{"二次对账是否一致？"}
    OK -->|是| Done["标记同步完成"]
    OK -->|"否 / 超时未处理"| Fail["标记失败，留待 retryFailed 重试"]
```

### 关键同步细节

- **稳定来源键与重复正文处理**：文档用 `sourceKey` 唯一定位（`DomainDocumentInput(sourceKey, title, domain, content)`）。块匹配不仅看 `contentHash`，还跟踪相同正文在同一篇文档里的**出现次数（第几次出现）**——一篇文档里两处写了同一句规则时，移动其中一处不会把两块错误合并。文档移动或更名时需同时核对顺序、父子关系与版本。
- **向量复用与重算**：`contentHash` 与 `embeddingModel` 都未变的块直接复用已有向量，不重复调用 Ollama；只有新增、正文变化或切换了 Embedding 模型时才批量编码（`batch-size: 8`，向量维度 `1024`，单次请求超时默认 `30000` ms）。全量重建（`rebuildAll`）时索引 `_meta` 里会记录 `embedding_model`，映射校验发现模型不一致会拒绝继续往旧映射写入。
- **状态变更**：停用或删除文档（`setEnabled` / `deleteDocument`）会递增文档版本并更新状态，ES 同步把对应块从索引删除或更新 `status`，停用块不参与 `status = 1` 的检索过滤。
- **对账与超时恢复**：每次 `syncDocument` 完成后都会执行 `reconcileDocument` 比对预期块集合、正文 Hash、启用状态和向量是否存在；首次对账不一致会自动再修一次并复查，第二次仍不一致才将文档标记为同步失败。处于待同步状态超过 `sync.pending-timeout-seconds`（默认 **300 秒**）的记录可由 `retryFailed` 重新调度。

### 别名安全与全量重建回退

ES 查询全部走别名 `ai_domain_knowledge`，不直接绑定物理索引名：

- 初始化时若发现同名实体索引已存在且不是别名，直接报错拒绝覆盖。
- `rebuildAll` 先新建物理索引 `ai_domain_knowledge_v<毫秒时间戳>`，建好 mapping 并批量灌入数据，校验新索引可用后再切换别名。
- 别名轮换维护 `ai_domain_knowledge_previous` 备份别名指向旧索引，便于回退。如果切换别名后发生异常（例如回执不确定或刷新失败），代码**保留新物理索引不删除**，优先保证线上查询不断流，再通过人工核对别名指向或回滚处理。

## 查询判断、改写与四路检索

领域层在检索前用 **D2 v2** 判断当前任务是否需要额外的业务解释。单纯问操作步骤或状态限制通常交给流程层，同时问原因、风险或跨业务影响时仍检索领域知识。判断模型与改写模型共用本地 4B（`qwen3:4b-instruct-2507-q4_K_M`，窗口 8192，`temperature: 0`，不开启思考 `think: false`）。

### 1. 判断与改写（`DomainQueryRewriter`）

提示词位于 `prompts/domain/query.md`，要求模型严格输出只含两个字段的 JSON：`needRetrieval`（布尔值）和 `rewrittenQuery`（改写后的检索问题）。输入附带最近对话历史，最多取 `history-turns: 2` 轮、累计不超过 `history-tokens: 1500` Token。

- 模型判断 `needRetrieval = false` 时本轮领域层跳过检索；若是显式强制搜索场景（`forceSearch = true`）模型却返回 `false`，代码强制覆盖为检索原句。
- 改写结果若与原文归一化后相同，视为无有效改写（`hasRewrite = false`），不重复走改写两路。
- **降级方向是 fail-open（偏向检索）**：模型超时（`llm.timeout-ms: 30000` ms）、返回 JSON 格式不合法、缺少字段、输入超长或改写输入超过模型窗口时，`DomainQueryRewriter.fallback` 返回 `needRetrieval = true` + 原句检索并标记 `degraded`。设计取舍是：判断模型偶尔抽风时宁可召回候选交给后面的评分控噪，也不让关键业务解释漏掉。

### 2. 四路召回与 RRF 归一化

原句和有效改写分别走 BM25 和向量两路，共最多 **4 路**（权重和为 1）：

- **`RAW_BM25`**（类型：关键词检索；RRF 权重：`0.2`）
  - 对 `content` 字段做 BM25，过滤 `status = 1`
- **`RAW_VECTOR`**（类型：kNN 向量检索；RRF 权重：`0.3`）
  - 原句 Embedding 向量余弦相似度检索
- **`REWRITE_BM25`**（类型：关键词检索）
  - RRF 权重：`0.2`
  - 说明：仅当存在有效改写时请求
- **`REWRITE_VECTOR`**（类型：kNN 向量检索）
  - RRF 权重：`0.3`
  - 说明：仅当存在有效改写时请求

每路参数：`top-k-per-route: 15`、`num-candidates: 100`（ES kNN 候选池）、超时 `retrieval.timeout-ms: 5000` ms。合并按 `chunkId` 取各路最佳名次，调用 `RrfFusion.score(k=5, weights, ranks)` 计算归一化检索分（仅未失败路径计入分母，单路失败只警告降级，权重按比例从分母排除）。

### 3. 入围限制、模型评分与 TopK

1. **先按 RRF 截入围池**：`ranked` 按检索分降序（同分按原句最佳名次、再按块 ID）排序，先截取 `rerank.candidate-limit: 15` 条进入模型评分——**不是所有合并候选都送去打分**，控制本地模型耗时。
2. **本地 4B 五档评分（`DomainRerankService`）**：提示词为 `prompts/domain/rerank.md`，分值档位为 `1、0.8、0.6、0.3、0.05`（在线相关性档位，区别于离线评测 A/B/C/D）。评分批次不是写死条数，而是按 Token 预算动态分批：输入预算 `input-budget: 6452`（扣除输出预留 `1024` 和余量 `716` 后约束候选正文长度），重试次数 `retry: 1`。
3. **严格校验与缺分剔除**：领域评分严格校验返回档位值是否合法。若某候选所在批次评分失败或返回缺 ID（`MISSING_SCORE`），该候选**直接不参与后续综合分排名**（不会拿 0 分或 RRF 分硬凑），并通过 `partialFailure` 警告“部分候选评分失败，未将缺分候选当作可信知识”。若全部批次失败（`rerankAllFailed`），本轮不新增领域知识。
4. **综合分与 TopK**：`综合分 = 0.6 × 归一化检索分 + 0.4 × 模型分`（`retrieval-weight: 0.6`）。过滤阈值 **`≥ 0.60`**，按综合分降序截取 **`TopK = 5`**。
5. **TopK 后同版本/父子去重（不递补）**：若某候选块自身已在会话 Map 中（内容 Hash 相同），或它的**父块已经完整展示在会话中**，记入重命中 `rehitIds` 并移除，空位不递补。

## 父子块升级与跨轮预算注入

命中子块只是第一步，为了让模型看到完整约束，`DomainKnowledgeService` 会在组装阶段尝试“升级成父块”：

- 结合本轮新入选子块与**会话里此前已保留的同父块子块**一起计算对父块的覆盖率。
- 满足以下任一条件时尝试用父块替换这些子块：父块本身较短（不超过 `short-parent-tokens: 400` Token），或已展示子块累计覆盖率 ≥ `coverage-threshold`（`0.70`）。
- **降级保护**：如果父块塞进去会超出 Token 预算，保留当前可用的子块，不因为追求完整父块把已命中的规则全部挤掉。
- 会话中**已展示完整父块**时，同父块的其他子块不再重复注入；已在工具中被查询过的未展开块也可通过 `read_domain_knowledge` 按 `blockIds` 补读。

### 预算与持久化参数

- 前置正文预算 `context.max-tokens: 17000`、宽限 `overflow-tokens: 2000`（硬上限 19,000 Token）；工具输出预算 `tool-max-tokens: 6000`。
- 会话状态保存在检查点 `domainKnowledge` Map（含块 ID、内容 Hash、版本）。HITL 恢复或新一轮开始时先执行 `revalidateOnly` / `revalidate`：回查 MySQL 确认块仍启用、文档未停用且版本/Hash 未变；服务复核异常时不覆盖检查点中的旧 Map。
- 主智能体与分析智能体通过各自的 `DomainKnowledgeInterceptor` 渲染可见 Map（两者正文格式一致，但各自维护可见版本去重）。领域知识是通用业务解释，可跨业务方向检索，但**具体取数仍受 SQL 授权限制**。

## 主动查询工具

- **`search_domain_knowledge`**：用模型传入的检索问题走四路检索与评分（同样支持判断降级），但**只返回当前调用方尚未展示的新块**，已在会话里的块按版本去重后放入已展示列表。只读操作，不修改三层共享 Map，也不累计升级共享父块。工具正文受 6,000 Token 预算约束，未展开部分在提示中给出块 ID
- **`read_domain_knowledge`**：输入块 ID 数组 `blockIds`（例如 System 省略提示里列出的块 ID），从 MySQL 读取并核对启用状态后返回正文。不触发新的向量检索

## 异常与降级矩阵

- **判断/改写模型超时、异常或 JSON 不合法**：降级为 `needRetrieval=true`、使用原句检索（`degraded=true`），不直接放弃领域知识
- **无有效改写（改写等于原句或为空）**：只发原句两路（`RAW_BM25`、`RAW_VECTOR`），失败路径不请求
- **Embedding 编码失败或超时**：向量两路标记失败并从 RRF 权重分母排除，BM25 两路继续；若因此导致无可用改写向量路由，剩余成功路由正常归一化
- **单路检索失败 / ES 超时**：该路标记 `failed`、警告降级，其余成功路径正常融合（分母只含未失败路径权重之和）
- **所有检索路径都失败（`allRoutesFailed`）**：返回“领域知识检索服务暂不可用，本轮未新增领域知识”，不注入本轮新候选；历史已保留且复核通过的块仍按会话状态保留
- **模型评分部分失败 / 全部失败**：缺分候选一律不参与综合分排名；全部失败时不注入任何本轮新领域块并提示“领域知识评分暂不可用”，不拿未经评分的候选凑数
- **前置检索或预算准备超时**：按超时降级处理并记录 trace，已复核的会话旧知识不因新检索超时而被清空

## 实现参考

- 检索与同步：`erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/capability/knowledge/domain/`（`DomainRetrievalService`、`DomainKnowledgeService`、`DomainQueryRewriter`、`DomainRerankService`、`DomainDocumentService`、`DomainIndexService`）
- 切片与向量：`erp-server/erp-search/src/main/java/com/qiheng/erp/search/domain/`（`MarkdownStructureParser`、`HierarchicalChunker`、`SemanticChunker`）
- 升级、预算与工具：`agent/knowledge/budget/DomainKnowledgeAssembler.java`、`DomainKnowledgeService.java`、`agent/knowledge/tool/SearchDomainKnowledgeTool.java`、`ReadDomainKnowledgeTool.java`
