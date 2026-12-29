# P3 指标搜索工具与现有知识工具统一改造

## 变更

- 新增 `search_metric_knowledge`：
  - 业务入口 `MetricKnowledgeService.searchForTool`：支持自然语言、指标名称与指标 ID；按用户模块权限过滤；与原指标检索一致执行 BM25、精确/扩展检索、融合评分与 MySQL 回表版本复核；按调用方当前可见 ID/版本过滤已存在或仅同版本的知识；服务异常返回 ERROR。
  - 工具 `SearchMetricKnowledgeTool` 注册给主智能体与分析智能体；只读，不写 `metricContext`；成功返回的指标才记入调用方独立 `toolShownVersions`；分析子图 `forAgent` 拥有独立展示记录。
  - `MetricToolFormatter` 统一四状态与固定文案（OK / ALREADY_PRESENT / NO_HIT / ERROR），完整定义计入 6000 Token 正文预算，超限只保留可按 ID 再搜的提示，不暴露检索分数/索引调试信息。
- 现有领域知识工具统一：
  - `SearchDomainKnowledgeTool` 改用 `DomainKnowledgeService.searchForToolByRefs` 传入当前可见块的文档/版本/Hash 引用；同 ID 版本变化视为新知识；服务端异常统一返回 ERROR 与固定文案。
  - `ReadDomainKnowledgeTool` 先经 MySQL 版本复核再按调用方当前可见正文与版本过滤重复，全部已存在返回 ALREADY_PRESENT；未在本轮显示的可信提示引用仍可补读，版本变化失效后返回 NO_HIT 与 invalidIds。
  - `DomainToolFormatter` 只输出四类状态与固定文案，移除响应中的检索分数、索引、内部 trace 调试字段。
- `ContextCompressionHook` 在摘要压缩成功后清空指标/领域运行时的工具已展示记录，使被压缩掉的工具正文可被重新搜索；共享知识 Map 不受影响。
- `MetricKnowledgeRuntime` / `DomainKnowledgeRuntime` 增加按版本/正文 Hash 的可见性视图与 `clearToolShown`。

## 验证

- `KnowledgeToolUnifiedTest` 3/3：指标工具新增/已存在/未命中/异常与固定文案、按可见版本去重、主图与分析子图工具展示隔离、压缩后可重取；领域工具统一状态与固定文案。
- `MetricKnowledgeServiceTest` 27/27：新增按 ID 搜索的权限、可见版本、版本更新与无权限边界。
- 领域工具与领域服务相关测试全部通过（重构后回归）。
- 全量回归：`mvn -pl erp-search,erp-ai -am test` exit 0（`p3-full-test.log`）。
