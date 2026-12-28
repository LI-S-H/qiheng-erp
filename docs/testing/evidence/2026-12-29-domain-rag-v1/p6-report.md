# P6 Agent 注入与工具实现与测试记录

- 新增 `SearchDomainKnowledgeTool`、`ReadDomainKnowledgeTool`、`DomainToolFormatter`、`DomainToolOutcome`、`DomainConfiguration` 及 `DomainInjectionTrace`；工具只接受可信服务端会话上下文，使用原生 `ToolContextHelper.getStateForUpdate` 写回 `domainKnowledge` 并同步运行时，工具返回结构化 JSON 含来源 ID、标题、路径、版本、正文和未展示补读提示，单次 6000 Token 且服从剩余容量。
- Agent 集成：主/分析注册两个工具与 `DomainKnowledgeInterceptor`、`DomainStateHook`；分析子图共享运行时块状态并通过 `AnalysisTool` 显式回写主运行状态更新点；`TrustedToolContextInterceptor` 仅从运行配置传递领域元数据；`ContextCompressionHook` 计入领域知识 Token 且摘要不包含领域正文；`MainAgentService` 仅新用户轮准备领域知识，恢复/确认只复核，记录 DOMAIN_RETRIEVAL 与 DOMAIN_INJECTION。
- 测试：
  - `DomainToolsTest` 3/3：可信上下文、搜索工具写回状态并隐藏已展示块、空白 query 拒绝、6000/小预算省略提示、read 工具不检索且拒绝无关/重复/超量 ID、记录轨迹；
  - `DomainAgentToolsIntegrationTest` 1/1：真实 ReactAgent + MemorySaver 下工具同轮状态更新持久化、下一模型收到 ToolResponse、系统提示不重复工具已展示块；
  - `DomainAgentToolsIntegrationTest` 等 `DomainAgentToolsIntegrationTest` 1/1；`MainAgentServiceDomainTest` 3/3：新用户轮自动准备+两类轨迹、领域失败降级不影响指标、审批恢复只复核不重复检索；
  - `AnalysisDomainKnowledgeTest` 1/1：分析智能体收到领域 System 模板与正文并记录 DOMAIN_INJECTION；`AnalysisToolDomainTest` 1/1：子图新增块回写主状态更新点；
  - `DomainKnowledgeCompressionTest` 1/1：领域 Token 触发压缩阈值且摘要输入不泄露正文、压缩后配置仍保留运行时；
  - `AiDomainKnowledgePropertiesBindingTest` 2/2；`DomainConfigurationAssemblyTest` 2/2（启用装配全部领域 Bean/工具，关闭不装配保留原路径）；
  - `DomainTraceMySqlIT`（`ERP_DOMAIN_REAL_IT=true` + 真实隔离 MySQL 库）1/1：工具与注入轨迹真实写入 `ai_agent_trace` 并可查询 JSON。
- 依赖与阻塞记录：`MainAgentService`、`MainAgentConfiguration`、`AnalysisAgentService`、`AnalysisCommand`、`AnalysisTool`、`AnalysisAgentConfiguration`、`application-ai.yml` 的集成改动位于他人尚未提交的指标层改动之上，无法仅以本功能差异块在干净基线独立构建；按交接规则未擅自提交他人指标改动，保留在工作区，待指标层提交后按依赖提交或合入；P6 测试在当前工作区真实通过。
