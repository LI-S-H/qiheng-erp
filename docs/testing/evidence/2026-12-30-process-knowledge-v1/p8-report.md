# P8 业务写操作流程知识门禁

## 变更

- 新增 `agent/knowledge/guard/ProcessOperationRegistry`：按现有 12 个订单写工具名称绑定 `process + operation`（采购/销售 8 个固定绑定，退货 4 个按方向绑定）；退货草稿按可信参数 `returnType`（缺失时更新的已存在退货单）确定 `SALES_RETURN`/`PURCHASE_RETURN`，退货提交/取消只按 `returnOrderId` 查询 `IReturnOrderService` 判断方向，不信任模型传入的 `returnType`、流程编码或知识 ID；查询/知识/分析工具不参与门禁；退货方向无法确定返回空绑定。
- 新增 `ProcessKnowledgeGuard`、`ProcessGuardResult`：
  - 直接调用 `AiProcessKnowledgeMapper.selectEnabledRules(processCode, operationCode)` 从 MySQL 精确读取流程规则与操作规则（不经过 ES/BM25/向量/RRF/小模型）；目录异常、规则缺失、绑定无法确定时禁止执行并返回 `NEED_PREREQUISITE_KNOWLEDGE`（executed=false，不暴露内部 ID/版本/编码/评分）。
  - 核对 `processContext` 中两条规则是否存在且版本/类型/启用状态与 MySQL 一致；规则已齐全且版本有效才放行。
  - 缺失/版本过期时返回缺失规则的完整正文与固定提示“本次{操作名}操作尚未执行，请先阅读以下操作规则，并重新确认操作条件。”；预渲染 Token ≤ 硬上限（10000+2000）时受控准入 `processContext`（原地替换新版本）。
  - 预算已满时不写 Map：按方案 13.6 在 `ProcessKnowledgeRuntime` 记录本次受控任务临时凭证（runId + 业务参数摘要 + 流程/操作版本 + 补漏次数），再次请求同任务同参数同版本时放行并清理；任务切换、参数业务对象变化、规则版本变化后失效；补漏次数上限 3 次，超过后拒绝且不再返回正文。
  - 普通搜索工具结果只记录工具展示版本，不进入 `processContext`，不能形成门禁放行凭证。
- 新增 `ProcessKnowledgeGuardHook`（AFTER_MODEL，order 80，权限校验 90 之后、HITL 0 之前）：对模型产出的写工具调用逐个执行门禁；任一批次调用被拦截时为所有调用写回 ToolResponse（被拦截调用为 `NEED_PREREQUISITE_KNOWLEDGE`，同批其他调用 `NOT_EXECUTED`），不进入人工确认/执行；放行时正常进入后续 HITL；受控准入的 `processContext` 与临时记录写回 State；记录 `PROCESS_GUARD` Trace（工具名、绑定、是否放行、临时/准入信息、Token/警告）。`ProcessGuardConfiguration` 受 `erp.ai.process-knowledge.enabled` 与模型开关控制；`MainAgentConfiguration` 注册 Hook。
- `ProcessKnowledgeRuntime`：权威 Map 支持门禁受控更新（`admitKnowledge`、`stateContextMap`）；新增 `processGuardTemp` 临时记录读取/写入/清理/恢复；`ProcessStateHook` 同步写入 `processContext` 与 `processGuardTemp`；`MainAgentService` 新轮、恢复运行、人工确认继续时从检查点恢复临时记录。
- 人工确认链路接入 `OrderConfirmationService`（新增可选 `ProcessKnowledgeGuard` 构造参数，兼容旧构造）：
  - 采购创建人工确认后直接调用 `purchaseOrders.createDraftFromConfirmation` 之前执行门禁；未放行时不创建采购单，写回 `NEED_PREREQUISITE_KNOWLEDGE` ToolResponse 与门禁状态并启动模型继续，放行则先持久化门禁状态再创建；已存在成功业务回执的幂等恢复路径保持原逻辑不重复创建。
  - 普通草稿/动作确认 `resolveDraftForUser`/`resolveActionForUser` 在人工确认恢复写回正常结果前重新核对规则版本；版本过期/规则缺失时不写正常回执，改写 `NEED_PREREQUISITE_KNOWLEDGE` ToolResponse 并持久化门禁状态；人工拒绝/失败回执不触发门禁并保持原结果；已成功业务回执与采购直写路径不重复执行业务。

## 验证

- 单测：`ProcessOperationRegistryTest` 1/1、`ProcessKnowledgeGuardTest` 5/5（准入/版本更新/普通搜索不放行/预算满临时记录与版本/任务/参数失效/补漏上限/目录异常/规则缺失/绑定失败/State 恢复）、`ProcessKnowledgeGuardHookTest` 2/2（写工具拦截、状态回写、查询工具跳过、批量调用全部不执行）、`ProcessKnowledgeGuardGraphTest` 1/1（真实 ReactAgent 图 + HITL + 门禁 Hook：工具未执行、未进入 HITL、第二次模型请求同时看到 ToolResponse 规则与 System 注入）、`PurchaseDraftConfirmServiceTest` 17/17（新增采购直写拦截与放行 2 项，原 15 项回归）、`OrderConfirmationServiceTest`（新增人工确认恢复版本复核与人工拒绝跳过 2 项）。
- 隔离真实集成：`ProcessGuardIT` 1/1 通过（`ERP_PROCESS_REAL_IT=true`，隔离随机 MySQL 库 + 真实 Redis 6379 + 真实 `RedisSaver`）：真实 MySQL 精确取规则/准入/版本更新重新拦截；预算满时不写 Map、临时记录经真实 RedisSaver 持久化并在重建 Saver 后恢复放行，日志 `p8-guard-it.log`。
- P8 全量回归 `mvn -pl erp-search,erp-ai -am test` exit 0：erp-search 64/0/0，erp-ai 1074（28 skipped）/0/0，日志 `p8-full-test.log`。
