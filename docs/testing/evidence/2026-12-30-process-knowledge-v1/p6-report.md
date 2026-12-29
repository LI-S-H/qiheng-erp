# P6 操作流程知识持久化与 System 注入

## 变更

- 新增 `ProcessKnowledgeRuntime`：服务端可信运行上下文，通过 `RunnableConfig` metadata `processKnowledgeContext` 传递；State 只持久化 `processContext`（`Map<Long, ProcessKnowledge>`）。记录权威 Map、本轮新增/重命中 ID、提示、渲染缓存、工具已展示版本（`markToolShown` / `clearToolShown`）、`visibleVersions()` 与渲染 Token 估算；仅 `MAIN` 视图，不向分析/SQL/报告提供 `forAgent` 副本。
- 新增 `ProcessKnowledgeRenderer`：按方案 11.3 模板渲染 `【ERP 操作流程知识】`，正文不展示内部 ID、版本、业务编码和评分；预算 10000 + 最后一条宽限 2000（硬上限 12000），整块省略不截断；补读提示按方案 5.3 展示 `ID {id}：{名称}` 与 `search_process_knowledge` 调用说明，区分新检索与版本更新文案；提示计入预算，超限时优先丢弃提示再回退整块正文。
- 新增 `ProcessKnowledgeAssembler`（agent/budget）：先预渲染计算预算，通过正常预算的新知识加入 `processContext`；跨过正常预算但不超过硬上限的最后一条完整加入并停止；超硬上限不进入 Map。省略记录仅在本轮展示补读提示后写入 `omittedKnowledgeRefs[PROCESS][id]=version`（同版本静默、新版本重新提示并懒更新、成功纳入或确认失效清理）；`stateReplace=false` 时保留旧检查点。
- 新增 `ProcessStateHook`（BEFORE_AGENT，order 120，REPLACE 写 `processContext`）、`ProcessKnowledgeInterceptor`（仅主智能体把渲染区追加到 System Message，幂等避免重复追加）、`ProcessInjectionTrace`（`PROCESS_INJECTION` 记录 Map/新增/重命中/工具展示/实际渲染/省略 ID、Token、是否宽限和渲染文本哈希）。
- `MainAgentService`：新增可选 `ProcessKnowledgeService` 注入；新用户轮在进入模型前准备流程知识并记录 `PROCESS_RETRIEVAL`，预算准入后随运行配置传递；恢复运行、人工确认继续只复核已有 `processContext`（不重新判断/检索）；完成时记录 `PROCESS_INJECTION`；异常降级为不注入且不覆盖旧检查点。
- `MainAgentConfiguration`：注册 `ProcessStateHook` 与 `ProcessKnowledgeInterceptor(MAIN)`；主智能体服务注入 `ProcessKnowledgeService`（缺失时保持原路径）。
- `TrustedToolContextInterceptor`：只从服务端运行配置传递 `processKnowledgeContext`，移除模型伪造值。
- `ContextCompressionHook`：压缩阈值计入 `ProcessKnowledgeRuntime` 渲染 Token（知识区不进入摘要）；压缩后调用 `clearToolShown` 允许工具重新取回被压缩正文。
- 分析、SQL 子图、报告智能体未注册流程拦截器与工具，不注入 `processContext`；`ProcessKnowledgeService.revalidateOnly` 供恢复场景使用，不触发改写/检索。

## 验证

- 单测：`ProcessKnowledgeRendererTest` 4/4、`ProcessKnowledgeAssemblerTest` 4/4、`ProcessKnowledgeInjectionTest` 3/3、`ProcessKnowledgeCompressionTest` 1/1、`MainAgentServiceProcessTest` 3/3、`TrustedToolContextInterceptorTest`（含流程元数据伪造防护）通过。
- 真实 Redis IT：`ProcessKnowledgeRedisIT` 1/1 通过（`ERP_PROCESS_REDIS_IT=true`，真实 Redis 6379）：真实 `RedisSaver` 持久化 `processContext`，重建 Redisson/Saver/Agent 后恢复，`ProcessContextState` 读回 Map，版本更新后按 MySQL 复核刷新/剔除停用项并重新注入，日志 `p6-redis-it.log`。
- P6 全量回归 `mvn -pl erp-search,erp-ai -am test` exit 0：erp-search 64/0/0，erp-ai 1053（28 skipped）/0/0，日志 `p6-full-test.log`。
