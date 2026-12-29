# P1 知识模块目录与职责重构

## 变更

- 保留 Maven 模块 `erp-search`、`erp-ai`，未新增 `erp-knowledge`。
- 智能体接入层迁入 `agent/knowledge/`：
  - `context`：`MetricKnowledgeRuntime`、`DomainKnowledgeRuntime`、`DomainInjectionTrace`、`KnowledgeConversationHistory`
  - `renderer`：`MetricKnowledgeRenderer`、`DomainKnowledgeRenderer`
  - `hook`：`MetricStateHook`、`DomainStateHook`
  - `interceptor`：`MetricKnowledgeInterceptor`、`DomainKnowledgeInterceptor`
  - `tool`：`SearchDomainKnowledgeTool`、`ReadDomainKnowledgeTool`、`DomainToolFormatter`
  - `config`：`KnowledgeToolConfiguration`
  - 预留 `budget`、`guard` 包用于 P2/P8。
- 知识业务层 `capability/knowledge/` 新增 `common/model/ConversationTurn`，`DomainBlockReference`；`MetricKnowledgeService`、`DomainKnowledgeService` 不再依赖运行时对象和 Spring AI 消息列表，仅返回权威数据/版本/轨迹；运行时由 `agent.knowledge.context` 构建。
- 领域补读改为中性引用参数，不把运行时对象传入业务 Service；配置中的工具 Bean 移到智能体接入层。
- 新增 `KnowledgeModuleBoundaryTest` 校验业务 Service 不依赖 `agent.*`、消息对象、`ToolContext`/`OverAllState`/`ToolResponseMessage`/Checkpoint，以及 `erp-search` 保持公共检索边界。

## 验证

- 定向回归：`MainAgentService*Test`、`Domain*Test`、`Metric*Test`、`Analysis*Test`、压缩/拦截器测试共 102 个用例全部通过。
- 全量回归：`mvn -pl erp-search,erp-ai -am test` exit 0（`p1-refactor-full-test.log`）；退出码 0，无失败/错误。
- 边界测试：`KnowledgeModuleBoundaryTest` 2/2、`DomainConfigurationAssemblyTest` 2/2 通过。
