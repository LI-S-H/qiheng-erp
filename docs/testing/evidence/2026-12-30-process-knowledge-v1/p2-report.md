# P2 三层知识统一预算准入及省略记录

## 变更

- 新增 `agent/knowledge/budget/`：
  - `KnowledgeBudgetPolicy`：指标 12000+256、领域 17000+2000、流程 10000+2000（流程在 P6 接入）。
  - `KnowledgeAdmissionOutcome`、`MetricKnowledgeAssembler`、`DomainKnowledgeAssembler`：先按最终渲染文本（含标题、正文、提示、格式）估算 token，通过预算后才把完整知识写入权威 Map；正常预算内继续尝试，进入最后一条宽限后加入并停止，超过硬上限则跳过并尝试后续更短候选；不截断完整规则；不被接受的候选不进入 Map。
  - 领域父块升级仅在完整父块通过预算时替换子块，失败时保留已有子块。
- 新增 `KnowledgeOmissionState`（State 键 `omittedKnowledgeRefs`，结构 `Map<String, Map<Long, Integer>>`）与 `KnowledgeOmissionStateHook`：
  - 只在补读提示真正展示后写入；同 ID 同版本静默跳过；新版本重新提示并懒更新；后续正式纳入 Map 或确认失效/删除时清理；复核异常（stateReplace=false）不修改记录；不写正文。
- `MetricKnowledgeRenderer` / `DomainKnowledgeRenderer` 支持“未注入正文的补读提示列表”，提示本身计入预算；预算不足时优先保留已通过准入的正文块、按上限裁剪提示数量。
- `MetricKnowledgeRuntime` / `DomainKnowledgeRuntime` 支持省略提示与 `clearToolShown`；`DomainKnowledgeRuntime` 保存被省略块的可信 `DomainBlockReference`，`read_domain_knowledge` 可读取未进入权威 Map 的提示块，并在 MySQL 版本变化后拒绝旧引用。
- `MainAgentService` 在指标/领域增强后调用准入装配，通过 `KnowledgeOmissionStateHook` 写入对应 Checkpoint；分析/恢复路径不重新执行新预算准入。

## 验证

- `KnowledgeAdmissionTest` 6/6 通过：正常预算、最后宽限、超硬上限跳过并继续更短候选、同版本静默/新版本懒更新/纳入后清理、复核异常不误删、父块升级成功与失败保留子块、省略提示引用与可信补读、非法记录清理、省略 State 兼容读取与 Hook 写入。
- `DomainKnowledgeServiceTest` 6/6 通过：新增未入 Map 可信提示引用补读与版本失效拒绝。
- 全量回归：`mvn -pl erp-search,erp-ai -am test` exit 0（`p2-full-test.log`）。
