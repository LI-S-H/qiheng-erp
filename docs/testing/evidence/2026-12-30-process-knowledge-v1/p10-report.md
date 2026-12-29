# P10 综合评测与验收报告

依据：`docs/plans/process-knowledge-v1/方案.md`、`docs/plans/process-knowledge-v1/交接提示词.txt`（方案原文未修改）。证据目录：`docs/testing/evidence/2026-12-30-process-knowledge-v1/`。

## 一、阶段提交

| 阶段 | 提交 | 说明 |
|---|---|---|
| P0 | `2a6717fe` | 补充知识层重构回归基线 |
| P1 | `5a26cc3f` | 分离知识业务与智能体接入能力 |
| P2 | `a2325c6d` | 统一知识预算准入和省略记录懒更新 |
| P3 | `2dea3324` | 增加指标搜索并统一知识工具返回行为 |
| P4 | `0244d0ac` | 实现流程知识存储及索引同步 |
| P5 | `99555872` | 实现流程知识多路检索与融合 |
| P6 | `5dbfc9d5` | 接入流程知识会话状态及系统提示 |
| P7 | `55103a26` | 增加流程知识搜索工具 |
| P8 | `eb8399b7` | 接入业务写操作流程知识门禁 |
| P9 | `1c34d5dd` | 补充 ERP 业务流程及操作规则知识 |
| P10 | `1599ba67`、`c750041f` 及最终评测提交 | 初审/复审问题修复、真实模型/检索对照实验与综合评测 |

未自动 push，未使用 `--no-verify`；未删除文件、未修改开发主库/主索引或覆盖他人数据。

## 二、按方案章节的实现位置与验收

### 三、知识模块目录重构（P1）

- 保留 `erp-search`、`erp-ai` 两模块，未新建 `erp-knowledge`；`erp-search` 仅增加通用版本化删除与向量读取，不引入业务/State/权限概念。
- 知识业务能力位于 `capability/knowledge/{metric,domain,process}`，未依赖 `agent.*`、`ToolContext`、`OverAllState`、`ToolResponseMessage`、Checkpoint；`KnowledgeModuleBoundaryTest` 遍历全部 `capability/knowledge/**` 与 `erp-search/**` 校验。
- 智能体接入位于 `agent/knowledge/{context,budget,renderer,hook,interceptor,tool,guard,config}`；业务服务不直接接触运行时对象。

### 四、五、统一知识预算及省略记录（P2/P6）

- `MetricKnowledgeAssembler`/`DomainKnowledgeAssembler`/`ProcessKnowledgeAssembler` 先预渲染再入权威 Map；流程预算 10000 + 2000（硬上限 12000），支持最后一条宽限、超大候选继续尝试较短候选、超硬上限不入 Map。
- 流程复核刷新后的已有知识同样受预算约束：刷新后超硬上限时移出权威 Map 并形成省略提示（`ProcessKnowledgeAssemblerTest` 覆盖）；恢复复核也复用同一预算准入。
- `KnowledgeOmissionState` 只保存 `类型→ID→已提示版本`；同版本静默、新版本懒更新并重新提示、纳入或确认失效清理；复核异常 `stateReplace=false` 不覆盖旧 Checkpoint。省略提示只有真正出现在最终渲染文本时才写入记录（无 ID 短提示回退不误记）。
- 真实 Redis：`ProcessKnowledgeRedisIT` 验证 `processContext` 与 `omittedKnowledgeRefs[PROCESS]` 经真实 `RedisSaver` 重建后恢复及版本刷新。

### 六、八、流程知识存储与索引同步（P4）

- MySQL 单表 `ai_process_knowledge`（`docs/database/sql/044_ai_process_knowledge.sql`，已同步 `init/01-schema.sql`、`schema/ai.md`、`sql/README.md`；修改数据库文档前已运行 `npm run preflight:frontend -- ai shared`）。
- ES 独立别名 `ai_process_knowledge`/物理 `ai_process_knowledge_v1`，仅存检索投影与 1024 维 `description` 向量（batch 8），不存完整 Markdown；`_meta` 记录 `managed_by` 与 `embedding_model`，初始化/复用别名时校验 mapping（含维度、IK 分词、keyword 子字段）。
- 仅 `description` 生成向量，未变化复用；增删改/启停用/逻辑删除、版本竞争保护、FAILED/PENDING 重试、只读对账、全量重建与别名轮换/回滚别名、过期索引清理与重建后同步状态修正；`ProcessDocumentService` 使用文档级统一锁避免导入与启停用并发竞态。
- 真实隔离 IT `ProcessDocumentSyncIT` 1/1 通过（随机 MySQL 库 + 随机 ES 索引 + 真实 qwen3-embedding:0.6b）。

### 九、操作流程前置判断及查询改写（P5）

- `prompts/process-query-system.md` 与方案 9.3 提示词一致；`ProcessQueryPrompt` 锁定 SHA-256 快照。
- `ProcessOllamaClient` 调用 Ollama `/api/generate`，`stream=false`、`think=false`、严格 JSON Schema、显式 `num_ctx/num_predict/temperature`，流程配置复用指标/领域用户级模型环境变量（不写死本机模型）。
- `ProcessQueryRewriter` 严格 JSON 解析（拒绝额外字段、重复键、尾随文字、类型错误）；合法 false 跳过、true 检索；协议异常/超时/窗口不足降级原句；`forceSearch=true` 强制检索；历史最多前 2 轮/1500 Token 按整轮丢弃，窗口不足按 2→1→0 降级。
- 真实 2B 验证见 P10 评测（`qwen3.5:2b-erp-24k`，`ollama ps` 确认加载 `CONTEXT=24576`）。

### 十、多路检索与对照实验（P5/P10）

- `ProcessRetrievalService` 五路召回：原文/改写 BM25（name=5/aliases=4/description=2）、原文/改写向量、名称/别名精确匹配；复用 `RrfFusion`（k=60，权重 1.0/1.0/0.8/0.8/1.5）；原文=改写不重复请求；无独立模型评分；单路失败降级、全失败不可用；按可见版本去重；相关性过滤允许零结果。
- `ProcessKnowledgeEvaluationIT` 在隔离真实 MySQL+ES+Ollama 上导入 40 篇文档并运行 9 条真实业务问题对照实验，结果见 `p10-evaluation.md` / `p10-evaluation.json`：

| 策略 | 检索路径 | Recall@5 | Recall@10 | MRR | 明显无关比例@10 | 方向混淆率(任一) | 方向混淆率(Top1) |
|---|---|---:|---:|---:|---:|---:|---:|
| A | 原始问题 BM25 | 0.583 | 0.944 | 0.911 | 0.711 | 1.000 | 0.000 |
| B | A + 改写 BM25 | 0.611 | 0.935 | 0.944 | 0.711 | 1.000 | 0.000 |
| C | B + 精确匹配 | 0.685 | 0.972 | 1.000 | 0.700 | 1.000 | 0.000 |
| D | C + 原始向量 | 0.759 | 1.000 | 0.944 | 0.689 | 1.000 | 0.000 |
| E | D + 改写向量（最终方案） | 0.833 | 1.000 | 1.000 | 0.689 | 1.000 | 0.000 |

- 实验 F 未实施：方案第一版明确不做独立模型评分。
- 最终真实管线（含预算准入）指标：必须知识命中率 18/18=1.0；新增相关知识比例 28/150=0.187；最终方向混淆 Top1=0、任一注入=1.0；重复注入率 0.0；多轮上下文补全成功（第二轮改写为“修改采购订单草稿中的数量字段为100。”，进程 Map 含采购订单修改规则）；改写耗时 P50=903ms/P95=4334ms（P95 包含一次模型冷/慢响应），检索 P50=45ms/P95=80ms，整轮准备 P50=846ms/P95=1013ms；流程 System 渲染 Token 平均 8806、最大 10617（预算 10000+2000 内）；搜索工具一次返回 18 篇/5980 Token（6000 正文预算内）；门禁首次返回 NEED 并准入 2 条规则、二次放行。
- 前置判断真实 2B 样本：`查昨天销售额` false、`最近库存为什么积压` true（未强制 false，如实记录）、`把刚才的回答改成两句话` false；连续可配置的模型超时/降级/方向切换等行为由单测与真实评测共同覆盖。

### 十一、会话持久化与 System 注入（P6）

- State 仅持久化 `processContext`（`Map<Long, ProcessKnowledge>`）与 `processGuardTemp` 临时门禁记录；运行时上下文 `ProcessKnowledgeRuntime` 通过 `RunnableConfig` metadata 传递，不进入 State。
- `ProcessKnowledgeRenderer` 按方案 11.3 模板渲染（不带 ID/版本/编码/评分），10000+2000 预算，整块省略与补读提示；`ProcessKnowledgeInterceptor` 仅主智能体追加 System；分析/SQL/报告未注册流程拦截器与工具。
- `ProcessStateHook`（order 120）与 `KnowledgeOmissionStateHook` 写入 State；`TrustedToolContextInterceptor` 只从服务端配置传递流程运行时并移除模型伪造值；`ContextCompressionHook` 计入流程渲染 Token 并在压缩后清空工具已展示记录；`MainAgentService` 新轮/确认恢复/人工确认继续时准备或复核并把结果传入运行配置与 Trace。
- Trace：`PROCESS_RETRIEVAL`（准备轨迹与工具检索）、`PROCESS_INJECTION`（权威 Map、实际渲染/省略 ID、Token、宽限、文本哈希）。

### 十二、统一知识工具（P3/P7）

- `search_metric_knowledge` 给主/分析；`search_domain_knowledge`/`read_domain_knowledge` 保留主/分析；`search_process_knowledge` 仅主智能体注册。
- 流程工具参数支持 `query`、可选 `processNames`/`operationNames`/`knowledgeIds`（仅名称或仅 ID 也可触发）；只读不改 `processContext`；按当前智能体可见版本去重；压缩后 `clearToolShown` 可重新获取；统一 `OK/ALREADY_PRESENT/NO_HIT/ERROR` 与方案 12.4 固定文案；6000 Token 正文预算，超限整条省略并以 `omittedIds` 提示按 ID 补读；不暴露内部评分/索引/版本；工具消息压缩后可取回；分析子图无流程工具。

### 十三、业务写操作流程知识门禁（P8）

- `ProcessOperationRegistry` 绑定 12 个订单/退货写工具到 `process+operation`；退货创建按可信 `returnType`，退货修改/提交/取消均按数据库既有退货单方向（忽略模型传入的相反 `returnType`）；未知/无法确定方向拒绝；查询/知识/分析工具不参与。
- `ProcessKnowledgeGuard` 直接查询 MySQL `selectEnabledRules`（不经 ES/BM25/向量/RRF/小模型）；目录不可用/规则缺失/绑定无法确定禁止执行；版本/类型/状态核对；缺失或过期返回完整规则正文与 `NEED_PREREQUISITE_KNOWLEDGE`（不暴露 ID/版本/编码）；预算允许时按实际渲染语义受控加入 `processContext`；预算满时不写 Map，写入 `processGuardTemp`（runId + 业务参数摘要 + 版本 + 次数上限 3），预检/人工确认阶段保留凭证，实际执行成功后 `consumeTemp` 清理；任务切换、参数业务对象变化、版本变化失效；普通搜索结果不作为放行凭证。
- `ProcessKnowledgeGuardHook`（AFTER_MODEL order 80，位于权限 90 与 HITL 0 之间）拦截缺失规则的写工具（真实图测试验证未执行工具、未进入 HITL、下一模型同时看到 ToolResponse 规则与 System 注入；权限拒绝时门禁不查询规则、不泄露知识正文）；批量调用任一写工具失败时整批响应未执行；`stateReplace=false` 降级时不写回空 `processContext`；受控准入后清理对应省略记录。
- `OrderConfirmationService`：采购创建直写路径在 `createDraftFromConfirmation` 之前执行门禁，未放行不创建并写回 NEED ToolResponse，成功后才消费临时凭证（幂等恢复已有回执不重复创建）；通用草稿/动作人工确认恢复前重新核对规则版本，业务已由前端完成而规则变化时保留真实回执并附带最新规则，不再谎报“未执行”；人工拒绝/失败跳过门禁。
- 真实隔离 `ProcessGuardIT` 1/1 通过（隔离 MySQL + 真实 Redis + 真实 RedisSaver）：真实 MySQL 规则查询/准入/版本更新重拦；预算满不写 Map、临时记录经真实 RedisSaver 持久化并在重建后恢复放行与消费清理。

### 十四、实际知识文档（P9）

- `docs/knowledge/process/` 40 篇文档：8 篇流程（采购订单、销售订单、采购退货、销售退货、入库、出库、库存调整、基础资料维护）+ 32 篇操作规则；含 front matter 元数据与完整章节/Mermaid 状态机；状态集合测试读取真实枚举源码对比，Mermaid 语法/声明状态/转换端点/代码围栏配对由 `ProcessKnowledgeDocumentsTest` 校验。
- `ProcessDocumentMarkdownLoader` 拒绝未知/重复 front matter 字段；`ProcessKnowledgeSeedRunner`（`erp.ai.process-knowledge.seed.enabled=true` 显式开关，默认关闭）提供受控幂等导入入口；`ProcessKnowledgeSeedIT` 在隔离真实 MySQL+ES+Ollama 中导入 40 篇全部成功、对账 clean、重复导入跳过。
- 未执行开发主库/主索引正式初始化（待明确授权范围后执行；当前未触碰）。

### 十五、Trace 和可观测性

- 新增/使用 `PROCESS_RETRIEVAL`、`PROCESS_INJECTION`、`PROCESS_GUARD`；复用现有 `ai_agent_trace`。记录原始/改写问题、路由候选/融合/去重/最终通过、预算与省略版本、渲染 Token/哈希、门禁放行与临时/准入信息。
- 已知边界：门禁 Hook Trace 的 `executed` 字段只表示“门禁阶段尚未执行”，业务是否最终执行由确认服务/业务回执记录；确认服务直写路径的门禁 Trace 尚未单独落表（见遗留风险）。

### 十六、测试与评测（汇总）

| 验证 | 结果 | 证据 |
|---|---|---|
| P10 全量回归 `mvn -pl erp-search,erp-ai -am test` | exit 0：erp-search 64/0/0，erp-ai 1086（28 skipped）/0/0 | `p10-full-test.log` |
| 隔离真实 MySQL+ES+Ollama：`ProcessDocumentSyncIT` | 1/1 通过 | `p4-process-sync-it.log` |
| 真实 Redis：`ProcessKnowledgeRedisIT` | 1/1 通过（processContext + omittedKnowledgeRefs 恢复） | `p6-redis-it.log` |
| 隔离真实 MySQL+Redis：`ProcessGuardIT` | 1/1 通过 | `p8-guard-it.log` |
| 隔离真实 MySQL+ES+Ollama：`ProcessKnowledgeSeedIT` | 1/1 通过（40 篇） | `p9-seed-it.log` |
| 隔离真实 MySQL+ES+Ollama：`ProcessKnowledgeEvaluationIT` | 1/1 通过（A-E 对照+最终管线+多轮+工具+门禁） | `p10-evaluation.log`、`p10-evaluation.md/json` |
| 真实图 + HITL + 门禁/权限组合 | `ProcessKnowledgeGuardGraphTest` 2/2 通过 | target surefire 报告 |
| 单元/回归（预算、省略、工具、提示词快照、检索、文档、门禁、确认服务等） | 全部通过（见 p2-p9 报告和 p10-full-test.log） | `p*-report.md` |

说明：以上测试区分模拟与真实环境：P4/P6/P8/P9/P10 隔离集成测试使用真实 MySQL/ES/Redis/Ollama；其余单测使用 Mock（Ollama HTTP mock、mock Service/Mapper 等），未将未执行的真实验证标为通过。

## 三、独立审核与复审

- 独立审核 A（方案符合性）与 B（测试/代码质量）初审判定需修复的 P0/P1：预算刷新绕过预算准入、门禁受控准入未清省略记录、版本漂移误当失效、退货修改方向信任模型 `returnType`、通用人工确认恢复谎报“未执行”、预算满临时凭证在确认前被清除（导致循环）、GuardHook 降级写回空 State、工具 schema `query` 必填不一致、已有渲染提示状态误记、权限与门禁组合缺测试、P5/P10 真实模型与对照实验未完成等。
- 已修复并补测试/真实证据：上述 P0/P1 以及 P2 多项（边界测试覆盖 process、可见版本取最大/展示版本、版本漂移使用 MySQL 权威版本、并发合并保留较新版本、文档级统一锁、别名 mapping 与 embedding_model 校验、重建后同步状态修正、省略记录真实 Redis 恢复测试、GuardHook 临时状态按 runId 清理、prompt 快照哈希、文档测试读取真实枚举源码、生产种子加载器/Runner）。复审结论见 `p10-review.md`（如有新增问题以该文件与最终回复为准）。

## 四、遗留风险与未验证项（如实记录）

1. **开发主库/ES 初始化未执行**：当前 `ai_process_knowledge` 开发数据未导入（需用户明确授权范围后开启 `erp.ai.process-knowledge.seed.enabled=true` 或等价受控导入）；未导入前默认开启门禁会拒绝无规则支撑的写操作。
2. **非采购创建的通用确认路径业务副作用发生在前端**：AI 通过 AFTER_MODEL 门禁在 HITL 前阻止缺规则确认，并在人工确认恢复时复核版本；若版本在卡片暂停期间变化，前端业务可能已执行，系统只能保留真实回执并附带最新规则提醒模型，无法撤销已发生的外部写入。
3. **检索质量参数仍可优化**：真实 9 题评测 Recall@10 达 1.0、必须知识命中率 1.0，但明显无关比例@10 约 0.689、新增相关知识比例约 0.187，System 平均 8769 Token；方向混淆 Top1 为 0 但 Top10 任一出现相反方向为 1.0。建议后续基于更大题集调整向量/BM25 阈值、路由 topK 与方向优先排序。
4. **真实业务写入端到端覆盖有限**：采购创建直写与 `createDraftFromConfirmation` 前拦截由确认服务单测（真实 Guard 逻辑）与 `ProcessGuardIT`（真实 MySQL/Redis 规则与临时凭证）分别覆盖，未在完整真实采购库表环境执行一遍人工确认→建单端到端；其余订单/退货前端直写路径受前端确认流程约束。
5. **部分 P2 观测/性能项**：确认服务直写/恢复路径未单列 `PROCESS_GUARD` Trace；流程准备无整体 5 秒 deadline（实测整轮 P50 860ms/P95 1041ms）；本地 Ollama 并发信号量只覆盖流程改写，未与指标/领域/embedding 共享 GPU 配额；域名/指标层原有“已有知识刷新预算”语义未做同范围改造；Mermaid 校验为自定义语法检查而非外部 Mermaid CLI 解析器；P9 未单独覆盖出入库 submit、基础资料新建等操作文档（按实际工具与流程重点覆盖创建/确认/取消/启停用/删除/编辑）。
6. **P8 报告补充**：门禁规则目录不可用时禁止写操作、MySQL 不可用拒绝均已在单测覆盖；ES 不参与门禁（方案 13.2 设计），未做“停 ES 但 MySQL 正常”的专门真实集成，但代码路径不访问 ES。

## 五、回滚方式

- 代码回滚：按阶段 `git revert` 对应提交（P1-P9 已独立提交，P10 最终提交单独回滚），不执行自动 push。
- 运行时关闭：设置 `erp.ai.process-knowledge.enabled=false` 可关闭流程存储/同步/工具/渲染/门禁 Bean 与 Hook，保留指标/领域原路径；已写入的 `processContext` 不参与注入。
- 数据回滚（如已获授权导入）：先备份 `ai_process_knowledge` 表及 `ai_process_knowledge` 别名指向索引；导入失败时停用种子开关，删除或恢复备份表数据，必要时用 `ProcessDocumentService.rebuildIndex()` 重建并轮换别名；测试使用随机隔离库/索引并在测试结束清理，不触碰开发数据。
