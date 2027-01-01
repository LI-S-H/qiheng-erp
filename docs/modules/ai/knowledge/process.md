# 操作流程层

[项目首页](../../../../README.md) / [模块总览](../../README.md) / [AI 智能体](../README.md) / [知识增强层](README.md) / 操作流程层

## 模块概述

操作流程层提供两类知识：**单据状态机**（解释整个业务单据有哪些状态、怎么流转）和**具体操作规则**（说明一次创建、编辑、提交、取消需要什么输入和前置条件）。

与其他知识层相比，操作流程层多一个关键职责：它直接支撑**写工具执行前的服务端门禁（`ProcessKnowledgeGuard`）**。也就是说，“让模型读懂规则”和“强制模型执行写操作前必须已读过当前版本规则”是两件事，代码把这两件事分开实现但相互衔接。

原始规则文档保存在仓库 `docs/knowledge/process/`（运行时默认种子目录，不要移动或改名），包含 8 篇流程状态机文档和 32 篇操作规则文档。可先在仓库浏览例如[采购订单流程](../../../knowledge/process/01-purchase-order-process.md)和[创建采购订单](../../../knowledge/process/02-purchase-order-create.md)。

## 数据建模与 MySQL / ES 职责

流程知识以**整篇 Markdown 短文**为单位存储和检索，不做领域层那样的子块切分：

- **MySQL（权威）**
  - **表 / 索引**：`ai_process_knowledge`
  - **保存字段与职责**：主键 ID、`process_code`（流程编码）、`operation_code`（操作编码，状态机文档为空或按类型区分）、`knowledge_type`（流程/操作类型）、名称 `name`、别名 `aliases`、描述 `description`、完整 Markdown 正文 `content`、版本 `version`、状态 `status`、同步状态
- **Elasticsearch（投影）**
  - **表 / 索引**：别名 `ai_process_knowledge`（物理索引 `<alias>_v1` 或 `<alias>_v<timestamp>`）
  - **保存字段与职责**：白名单字段：`id`、`knowledgeType`、`name`、`name.keyword`、`aliases`、`aliases.keyword`、`description`、`embedding`（1024 维 `dense_vector`，cosine）、`version`、`status`

ES 映射有三个经过 `validateMapping` 强校验的特点：

1. **只对 `description` 生成向量**（代码注释明确：“只对 description 生成向量；ES 只保存检索投影，完整正文以 MySQL 为准”）。向量模型复用领域层的 `qwen3-embedding:0.6b`（1024 维）。
2. **BM25 对 `description` 使用 IK 中文分词器**：索引分析器 `ik_max_word`（细粒度分词）、搜索分析器 `ik_smart`（智能切词），mapping 校验不通过直接抛异常拒绝启动索引初始化。
3. **精确匹配依赖 `.keyword` 子字段**：`name.keyword` 和 `aliases.keyword` 用于流程/操作名称的精确匹配。

## 文档生成、种子导入与索引同步

- **种子加载器**：`ProcessDocumentMarkdownLoader` 解析 `docs/knowledge/process/*.md` 顶部的 front matter（名称、别名、描述、流程/操作编码等）和正文，生成受控文档对象。
- **种子导入器**：`ProcessKnowledgeSeedRunner` 默认关闭（`ERP_AI_PROCESS_SEED_ENABLED=false`），通过 `ProcessDocumentService` 幂等导入：按编码定位已有记录，比较正文/描述/别名 Hash 决定是否递增版本或跳过；相同内容重复导入不会生成新版本。通过环境变量 `ERP_AI_PROCESS_SEED_ENABLED` 开启后，需保证工作目录能找到 `seed.directory`（默认 `docs/knowledge/process`，可用 `ERP_AI_PROCESS_SEED_DIRECTORY` 覆盖）。
- **单篇同步与版本乐观写入**：`ProcessIndexService.syncDocument` 用 ES 文档 ID = 知识主键 ID，写入时指定外部版本号 `version`（防止旧同步任务覆盖新版本），然后 `refresh` 并回读 ES 文档比对（发现不一致会再写一次并刷新复查）。已停用或删除的文档从 ES 删除。
- **对账与全量重建**：`reconcileDocument` 对比描述、别名、版本、状态与向量是否存在，同时检查全局孤儿 ID。`rebuildAll` 先建新物理索引、校验 mapping、批量写入后执行 `validateRebuilt` 数量/内容核对，再用 `rotateAliases` 把旧物理索引挂到备份别名 `ai_process_knowledge_previous` 上，新索引切到主别名 `ai_process_knowledge`。`cleanupStaleIndices(protectionMs)` 定期清理不再被主/备份别名引用且超过保护期的旧 `alias_v*` 索引。

## 检索流程与评分参数

### 1. 前置判断与改写（仅主智能体）

`ProcessQueryRewriter` 使用本地 4B 模型，最多参考最近两轮对话（合计 1500 Token），只输出 `needRetrieval` 和 `rewrittenQuery`。常规改写不提取名称列表，精确检索仅在有显式名称时触发。

- 与领域层相同，判断模型异常、超时、格式错误或整体预算耗尽时采取**fail-open 降级**：`needRetrieval = true` 用原句检索，避免规则漏检。
- 整个流程准备受共享截止点约束，`query.prepare-timeout-ms` 默认 **5000 ms**（覆盖排队、模型、检索、回查与状态复核总耗时）。

### 2. 多路检索（最多五路）

当判断需要检索时，请求以下路径（仅存在有效改写时请求 `REWRITE_*`，仅当 `exactNames` 非空时请求 `EXACT_NAME`）：

- **`RAW_BM25`**（检索类型：BM25；RRF 权重：`1.0`）
  - **目标字段**：名称（权重 5）、别名（权重 4）、描述（权重 2，`description-weight: 2`）
- **`REWRITE_BM25`**（检索类型：BM25）
  - RRF 权重：`1.0`
  - 目标字段：改写后查询同样按上述字段权重检索
- **`RAW_VECTOR`**（检索类型：kNN 向量）
  - RRF 权重：`0.8`
  - 目标字段：`description` 对应向量
- **`REWRITE_VECTOR`**（检索类型：kNN 向量）
  - RRF 权重：`0.8`
  - 目标字段：改写查询向量
- **`EXACT_NAME`**（检索类型：terms 精确匹配；RRF 权重：`1.5`）
  - **目标字段**：`name.keyword`、`aliases.keyword`

检索参数：每路 `top-k-per-route: 15`、`num-candidates: 100`、单路超时 `5000` ms。RRF 平滑常数 **`k = 60`**（比指标/领域的 k=5 大得多——k 越大，第 1 名与第 10 名的 RRF 分差越小，单路排名的权重相对缓和，更依赖多路重合与后续模型评分）。`EXACT_NAME` 命中在 RRF 中按第 1 名参与计算。

### 3. 评分前相关性预过滤（流程层特有）

流程层不是把合并后的前 N 名直接送给模型打分，而是先过 `relevanceRejection` 相关性门槛，**满足以下任一条件才进入评分池**：

1. 精确匹配命中（`exactHit = true`）；**或**
2. 向量最高分 `maxVectorScore ≥ 0.45`（`min-vector-score`）；**或**
3. BM25 最高分 `bestBm25Score > 0` 且达到本轮最高 BM25 分数的相对比例（`bestBm25Score ≥ maxBm25 × 0.25`，即 `min-bm25-relative-score`），**并且**候选名称/别名与查询或精确名称有词面重叠（`hasNameOverlap`）。

三道条件都不满足的候选标记 `NO_RELEVANCE_SIGNAL` 直接淘汰，避免“流程名称全是行业常见词”导致 BM25 把八竿子打不着的单据规则拉进候选。

### 4. 模型评分协议、TopK 与去重

通过预过滤后，按 RRF 排序截取最多 `candidate-limit: 15` 条进入 `ProcessRerankService`（提示词 `prompts/process-rerank.md`）：

- **R1 五档评分**按业务对象、交易方向、动作和当前阶段判断规则能否解决问题。相同业务词不能单独支持高分。每批最多 5 条，模型按输入顺序返回 `1、0.8、0.6、0.3、0.05` 之一，服务按 ID 还原并校验整批结果。
- **批次失败隔离**：某一批出现超时、缺项、重复或未知 ID、非法档位值时，该批候选记为 `RERANK_FAILED` 不注入新规则，**不再拖垮其他已成功的批次**（若整体评分服务抛异常导致服务不可用，则本轮保守不新增流程知识并提示）。
- **[E4 筛选规则](evaluation.md#流程专项实验与-e4-选型)** 采用 `0.50 × 归一化检索分 + 0.50 × 模型分`。保留综合分 ≥ 0.75 的前三项，再剔除已展示的同版本规则（`ALREADY_PRESENT`），第四名不递补。

## 会话注入与主动补查

- **会话 Map 与预算**：流程运行时 Map 保存在检查点 `processContext`，软预算 `max-tokens: 10000`、宽限 `overflow-tokens: 2000`（硬上限 12,000 Token）。`ProcessKnowledgeAssembler` 按排序准入正文，放不下的规则记入 `omitted` 并附带名称/ID 提示，模型可调用工具补读。前置流程知识同样只对**主智能体**注入（`ProcessKnowledgeInterceptor(AGENT_MAIN)`），不传给分析智能体和 SQL 子图。
- **主动工具 `search_process_knowledge`**：仅主智能体可见，按业务问题或流程/操作名称补查，返回完整规则短文（工具输出预算 `tool-max-tokens: 6000`）。工具补查是只读的，不会自动满足门禁对运行时 Map 的要求——门禁需要的是会话运行时状态中的有效规则记录。

## 写工具前置门禁

门禁（`ProcessKnowledgeGuard`）回答的问题是：**模型即将调用一个会改业务数据的写工具时，它是否已经在当前会话里拿到过该操作对应的有效规则？**

`ProcessOperationRegistry` 把采购、销售、退货各自的 4 个写工具（共 **12 个**写工具）绑定到固定的 `(processCode, operationCode)`。注意：规则文档有 40 篇（8 流程 + 32 操作），但受门禁保护的写工具是 12 个——查询类工具、知识检索工具不挂这个门禁。绑定关系写在服务端代码/配置里，模型无法通过传参指定或跳过规则 ID。

`ProcessKnowledgeGuardHook` 在写工具执行前调用 `ProcessKnowledgeGuard.check(toolName, arguments, runtime, runId)`：

```mermaid
sequenceDiagram
    participant A as 主智能体
    participant G as 门禁 Hook
    participant R as 会话规则 Map
    participant DB as MySQL 规则表
    participant H as HITL 确认

    A->>G: 调用写工具（工具名与参数）
    G->>G: 查服务端绑定规则编码
    G->>R: 检查规则与版本
    alt 规则目录不可用
        G-->>A: 拦截并说明原因
    else 缺规则或版本过期
        G->>DB: 读取当前启用规则全文
        G->>R: 试算 Token 预算
        alt 预算可容纳
            G->>R: 写入规则 Map
            G-->>A: 本次不执行，返回补规则提示
        else 预算已满
            G->>R: 记录本次任务临时凭证
            G-->>A: 临时放行本次调用
        end
    else 规则有效
        G->>H: 放行，进入人工确认
        H-->>A: 返回处置或执行结果
    end
```

关键设计点：

- **缺失补规则不执行本次动作**：首次缺规则时，门禁把规则正文补进会话 Map，但本次工具调用返回 `NEED_PREREQUISITE_KNOWLEDGE` 不执行写入，让模型先读到规则再发起调用（避免模型在没读规则时就凭参数幻觉组装单据）。
- **预算满时的临时凭证（防死锁）**：如果会话流程预算已经塞满，硬要把新规则塞进去会导致之前的规则被挤掉、下一轮又缺别的规则。此时门禁允许把本次规则写入**临时凭证**，凭证绑定当前运行 `runId` 和工具参数摘要（`businessKey(arguments)`，代表本次操作的业务对象）。参数对应的业务对象一旦变化，临时凭证自动失效；业务执行成功后由 `consumeTemp` 清理；用户拒绝或新任务切换也会自然失效。Trace 中标记 `temporaryProvided = true` 便于审计。
- **恢复不丢凭证**：主图在每次组装运行时后通过 `restoreGuardTemp` 把检查点里保存的临时门禁凭证恢复到 `ProcessKnowledgeRuntime`，保证确认卡片来回几轮后凭证不会意外丢失。
- **门禁边界**：门禁只保证“模型看过对应规则”，**不保证参数合法、不保证权限足够、不保证库存够用**。这些仍然由 `OrderToolPermissionHook`、HITL 人工确认和最终的业务 Service 校验负责。若前端已经执行了业务动作并带回回执，恢复时门禁与模型只能如实反映结果，不能撤销已发生的外部写入。

## 异常与降级

- **判断/改写模型失败、超时或预算耗尽**：fail-open 降级为原句检索（`needRetrieval=true`），保留原句 BM25 和向量两路
- **向量编码或向量检索失败**：向量路径标记失败，不计入 RRF 分母，BM25 与精确路径继续
- **相关性预过滤后候选为空**：不调用模型评分，本轮新增为空（不报错给模型造成幻觉）
- **单批评分超时/条数不符/ID 集合异常/非法档位**：该批候选记为 `RERANK_FAILED` 不注入新规则；其他正常批次仍可注入
- **整体评分异常 / 全部路径不可用**：本轮不注入新流程知识并警告“流程评分暂不可用”，门禁原有业务规则保留
- **门禁读取规则表异常**：门禁 fail-closed（阻止本次写操作），返回原因说明，绝不因查不到规则而放行写操作

## 实现参考

- 检索与评分：`erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/capability/knowledge/process/ProcessRetrievalService.java`、`ProcessRerankService.java`、`ProcessQueryRewriter.java`
- 索引与种子：`process/index/ProcessIndexService.java`、`ProcessDocumentService.java`、`ProcessKnowledgeSeedRunner.java`、`ProcessDocumentMarkdownLoader.java`
- 门禁与 Hook：`agent/knowledge/guard/ProcessKnowledgeGuard.java`、`ProcessOperationRegistry.java`、`agent/knowledge/hook/ProcessKnowledgeGuardHook.java`
