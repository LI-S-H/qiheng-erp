# P5 操作流程知识检索及模型前置判断

## 变更

- 新增 `prompts/process-query-system.md`：原文引入方案第九节 9.3 提示词（`ProcessQueryPrompt` 读取并计算 SHA-256 快照）。
- 新增 `ProcessOllamaClient`：调用 Ollama `/api/generate`，`stream=false`、`think` 按配置、显式传 `format` JSON Schema、`options.num_ctx/num_predict/temperature`，同机 GPU 并发信号量 1；2B 地址/模型/上下文/超时全部来自 `erp.ai.process-knowledge.llm`（继承用户级环境变量，不写死本机模型）。
- 新增 `ProcessQueryRewriter`、`ProcessQueryDecision`、`ProcessJsonSupport`、`ProcessModelException`：
  - 严格 JSON 解析（拒绝尾随文字、重复键、非对象、额外字段、类型错误）；
  - 合法 false 跳过；合法 true 检索；协议异常/超时/模型窗口不足降级原句检索；`forceSearch=true` 时模型返回 false 也强制原句检索；
  - 历史最多前 2 轮、1500 Token 按完整轮从最旧丢弃，再按模型窗口 2→1→0 降级；
  - 输入采用方案 9.4 文本格式（近期对话 + 当前用户问题），纯格式改写请求（如"改成两句话"）直接跳过。
- 新增 `ProcessRetrievalService`、`ProcessRetrievalResult`、`ProcessRetrievedCandidate`、`ProcessRetrievalTrace`：
  - 五路召回：原文/改写 BM25（复用 `erp-search` `SearchService.multiSearch`，字段权重 name=5/aliases=4/description=2）、原文/改写向量（复用 `EmbeddingService` 与 `VectorSearchService`）、名称/别名精确匹配（`name.keyword`/`aliases.keyword`）；原文与改写相同不重复检索；
  - 复用 `RrfFusion`（k=60，权重 原文BM25=1.0/改写BM25=1.0/原文向量=0.8/改写向量=0.8/精确=1.5）；不引入独立模型评分；
  - 相关性过滤：精确命中、向量相似度达阈值（0.45）或 BM25 名称/别名重叠（完整名称包含或至少两个不同二字片段重叠；查询仅两字时允许单片段），不相关候选允许全部过滤返回零条；
  - 单路失败降级并记录 warning；全部失败标记不可用；已有可见知识按 ID+版本去重进入 `rehitIds`，新版本重新进入候选；
  - 检索轨迹记录各路命中、候选来源与分值、重命中与通过 ID，供 P10 对照实验统计。
- 新增 `ProcessKnowledgeService`、`ProcessTurnResult`、`ProcessTurnTrace`、`ProcessContextState`、`ProcessKnowledge`：
  - 业务层返回中性 `ProcessTurnResult`（权威 Map、版本/失效、提示、轨迹），不接触智能体运行时对象；
  - 已有 `processContext` 恢复兼容（Redis 反序列化 Map 字段白名单）并按 MySQL 最新版本/状态复核；
  - 检索候选回查 MySQL 校验 ID/类型/版本/启用状态后合并；MySQL 或检索不可用返回受控提示与状态标记；
  - `revalidateOnly` 用于恢复/人工确认继续，不重新判断或检索。
- `ProcessConfiguration` 装配 `ProcessQueryRewriter`、独立 `processVectorSearchService`、`processRetrievalService`、`ProcessKnowledgeService`；`DomainConfiguration` 补充 `@Qualifier` 避免多 `VectorSearchService` 歧义；`application-ai.yml` 已有流程配置继承用户级模型环境变量。

## 验证

- `ProcessQueryRewriterTest` 3/3：提示词/模型参数/输入格式、false/true/force 与异常降级、历史轮次/Token/窗口降级与格式跳过。
- `ProcessRetrievalServiceTest` 6/6：五路召回与加权 RRF、精确命中、相关性过滤、版本去重、单路/全路降级、原文=改写不重复、向量失败降级。
- `ProcessKnowledgeServiceTest` 5/5：已有知识复核、MySQL 回查/版本/失效、无新增提示、不可用降级、revalidateOnly 不检索。
- 配置装配 `ProcessConfigurationAssemblyTest` 2/2；P4 同步/导入相关单测 7/7。
- P5 全量回归 `mvn -pl erp-search,erp-ai -am test` exit 0：erp-search 64/0/0，erp-ai 1036（28 skipped）/0/0，日志 `p5-full-test.log`。
