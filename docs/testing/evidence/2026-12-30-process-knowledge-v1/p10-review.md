# 独立审核与复审记录

审核对象：启衡 ERP 流程知识 P1–P9（初审核对 HEAD `1c34d5dd`；复审核对修复提交 `1599ba67` 及当前工作区）。
审核方式：两个独立只读审核智能体分别按方案原文/交接提示词做符合性审核与测试/代码质量审核，未修改任何文件；主实施方按问题清单逐项修复并复测。

## 初审问题与修复

| 级别 | 问题 | 修复与验证 |
|---|---|---|
| P0 | 预算已满时 `guardTemp` 在 Hook 预检放行时被清除，人工确认再次门禁会丢失凭证导致重复补规则循环 | `ProcessKnowledgeGuard` 预检/确认放行不再提前清理临时凭证；新增 `consumeTemp` 在真实业务执行成功后清理；`OrderConfirmationService` 采购创建成功/通用确认写回后消费；补 `ProcessKnowledgeGuardTest`/`ProcessKnowledgeGuardHookTest`/`ProcessGuardIT` 跨 Hook→确认→执行链路测试 |
| P0 | 通用人工确认恢复在业务已由前端执行后才发现规则版本变化，却返回 `NEED_PREREQUISITE_KNOWLEDGE, executed=false`，与真实状态矛盾 | `resolve()` 保留真实业务回执并附带“本次业务操作已由人工确认并完成，但操作流程规则已更新或补充，请先阅读以下最新规则…”；`OrderConfirmationServiceTest` 更新为验证真实回执与规则正文同时存在；采购创建直写仍在 `createDraftFromConfirmation` 前拦截 |
| P1 | 复核失败/降级 `stateReplace=false` 时，GuardHook 仍写回空 `processContext` 覆盖历史 Checkpoint | `ProcessKnowledgeGuardHook` 仅在 `runtime.stateReplace()` 时写回 `processContext`/`processGuardTemp`；补 `ProcessKnowledgeGuardHookTest.degradedRuntimeDoesNotOverwriteHistoricalProcessContextState` |
| P1 | 已有知识在 MySQL 复核刷新后正文变大时绕过预算准入，超硬上限正文仍留权威 Map | `ProcessKnowledgeAssembler` 对已有刷新条目同样按硬上限裁剪为省略提示并记录版本；`revalidate()` 复用准入；补超大刷新条目单测 |
| P1 | 退货修改方向优先信任模型 `returnType`，与数据库既有退货单方向冲突时可能取错规则 | `ProcessOperationRegistry` 仅 CREATE 使用 `returnType`，UPDATE/SUBMIT/CANCEL 均以数据库既有退货单方向为准，无法核实则拒绝；更新 `ProcessOperationRegistryTest` |
| P1 | 省略提示状态在 Renderer 回退无 ID 短提示时仍被写为已提示；Assembler/Renderer/Guard 预算语义不一致 | Assembler 在最终渲染文本实际展示 ID 后才写 `omittedKnowledgeRefs`，未展示则 `retainPromptOmitted` 清理；Guard 预算改用同一 Renderer 实际渲染结果判断；Renderer 遇到单条过大继续尝试后续较短候选；补测试 |
| P1 | 权限拒绝与门禁 Hook 组合无验证，存在无权限用户收到规则正文风险 | `ProcessKnowledgeGuardGraphTest.permissionDeniedCallIsNotReplacedByKnowledgeGuardResponse` 真实图验证权限拒绝优先、门禁不查询 MySQL、不泄露规则正文 |
| P1 | `search_process_knowledge` 的 `query` schema 必填但实现支持仅 ID 补读；仅名称参数被拒 | `query` 标记 `required=false`；仅 `processNames`/`operationNames` 可用名称拼接触发检索；空参数校验统一；补单测 |
| P1 | P5 真实模型与 A-E 对照实验未完成 | `ProcessKnowledgeEvaluationIT` 修复并通过（真实 2B `qwen3.5:2b-erp-24k` num_ctx=24576 + 隔离 MySQL/ES/Ollama），输出 `p10-evaluation.md/json`，A-E Recall@5 0.583→0.833、Recall@10 0.944→1.000、MRR 0.911→1.000，最终必须知识命中 18/18 |
| P2 | 知识业务边界测试未覆盖 process | `KnowledgeModuleBoundaryTest` 遍历全部 `capability/knowledge/**` 校验不依赖 `agent.*`/运行时对象 |
| P2 | 工具展示版本被旧 Map 版本覆盖；`stateContextMap` 暴露可变 Map | `visibleVersions` 取 System 与工具展示版本最大值；`stateContextMap` 返回快照，Hook 显式写回受控快照 |
| P2 | 版本漂移被当作失效并误清省略记录；并发回查可能旧版本覆盖新版本 | ES 版本滞后时采用 MySQL 权威版本；合并时按版本取较新；补对应断言 |
| P2 | MySQL 版本不一致/提示裁剪语义等边界 | 仅在确认不存在/停用/类型不符时清理失效记录；提示裁剪与官方预算对齐 |
| P2 | 文档导入锁竞态与业务键/ID 锁不一致 | `ProcessDocumentService` 改用统一文档级锁 |
| P2 | 别名已存在不校验 mapping；重建后 FAILED/PENDING 状态未修正；映射缺少 `embedding_model` 校验 | `initializeAlias` 校验既有物理索引 mapping；`validateMapping` 校验 `embedding_model`；`rebuildAll` 成功后按当前版本修正同步状态 |
| P2 | 门禁临时状态旧 runId 长期残留 | `ProcessStateHook`/`GuardHook` 按当前 `runId` 清理旧临时记录；新任务/参数变化失效 |
| P2 | 门禁受控准入后未清理 `omittedKnowledgeRefs` | `ProcessKnowledgeGuardHook` 在规则准入时同步从省略状态中移除对应 ID |
| P2 | 生产/开发库缺少受控种子入口，测试加载器重复解析且不拒绝重复字段 | 新增 `ProcessDocumentMarkdownLoader`（拒绝未知/重复 front matter）、`ProcessKnowledgeSeedRunner` 与显式开关 `erp.ai.process-knowledge.seed.enabled=true`（默认关闭） |
| P2 | 文档测试硬编码状态集合、未读取真实枚举；提示词快照哈希未锁定 | 测试改为读取真实枚举源码常量；增加方案 9.1/9.3 提示词 SHA-256 快照断言 |
| P2 | 省略记录无真实 Redis 恢复测试；证据日志缺少测试计数/BUILD SUCCESS | `ProcessKnowledgeRedisIT` 增加 `omittedKnowledgeRefs[PROCESS]` 经真实 RedisSaver 恢复断言；P4/P6/P8/P9/P10 关键日志重跑为完整 Maven 输出（含 Tests run/BUILD SUCCESS/exit） |
| P2 | 取消采购订单文档权限与智能体工具权限差异 | 文档明确区分后端接口 `purchase:create` 与智能体工具 `purchase:manage` |

## 复审核对（第二轮）

两个独立审核智能体在修复提交 `1599ba67` 后复审，确认初审主要 P0/P1 已修复（预算满临时凭证保留并消费、确认恢复真实回执、降级不覆盖 Checkpoint、退货方向按数据库、权限+门禁联合图测试、真实评测通过），并指出以下残余，已继续修复：

| 复审级别 | 问题 | 处理 |
|---|---|---|
| P1 | `MainAgentService.resumeAfterConfirmation` 使用 applier 应用前的旧 Checkpoint 重建运行态，会覆盖确认服务刚写入的 guardState/临时凭证清理/省略状态 | 应用 applier 后重新读取最新 Checkpoint 构建运行态；两处恢复路径合并 `revalidate` 返回的 omissionState 并恢复最新 guardTemp；补相关回归 |
| P1 | `ProcessIndexService.rebuildAll` 在别名已切换到新索引后，若刷新/同步状态回写异常会进入 catch 删除在线新物理索引 | 增加 `switched` 标记，切换成功后的刷新与同步状态回写改为 best-effort 并仅告警，不再删除新索引；补单测 `rebuildKeepsSwitchedIndexWhenPostSwitchSyncStatusWriteFails` |
| P1 | 人工确认恢复时 Guard 无规则正文（目录不可用/规则缺失/绑定失败/补漏上限）仍拼接含“尚未执行”的 message，与已完成回执矛盾 | 区分有规则正文（保留真实回执+最新规则）与无规则正文（真实回执+“暂时无法核实或提供操作流程规则，请稍后重试核实，切勿重复执行业务”，不含“尚未执行”）；补单测 |
| P2 | 预算提示“是否展示”仍靠全文子串、提示裁剪可能静默丢候选、恢复复核 omission 丢弃 | Renderer `Rendered` 新增结构化 `listedHintIds`；Assembler 以实际渲染 `includedIds` 收敛权威 Map、以 `listedHintIds` 写省略状态，提示优先保留并在不足时紧凑回退；恢复路径使用 revalidate 返回的 omissionState；补预算/提示测试 |
| P2 | 搜索工具 `rehitIds` 未按 MySQL 权威版本复核，ES 旧版本在 MySQL 升级后可能误判已展示 | 对 `rehitIds` 一并批量回查 MySQL，版本变化时返回权威正文并记录 warning；补对应单测 |
| P2 | 种子 Runner/加载器无直接测试、仅名称检索无测试、配置无 seed 占位 | 新增 `ProcessKnowledgeSeedRunnerTest`（重复/未知 front matter 拒绝、导入/跳过/失败汇总、缺目录）；补仅名称检索单测；`application-ai.yml` 增加 `erp.ai.process-knowledge.seed.enabled/directory` 默认关闭占位 |
| P2（保留风险） | 确认服务直写/恢复路径未单独记录 `PROCESS_GUARD` Trace；真实采购库表人工确认端到端未跑；省略记录对已停用且不再命中的 ID 无主动清理；检索噪声与 16.2 前置判断真实样本存在偏差；`availableTokens` 未接入模型实际窗口；整体 deadline/GPU 配额、Mermaid 外部解析器、开发库初始化待授权 | 已如实写入 `p10-report.md` 第四节遗留风险；未将未验证项标为通过 |

修复后重新执行：`mvn -pl erp-search,erp-ai -am test` exit 0（erp-search 64/0/0，erp-ai 1086（28 skipped）/0/0，日志 `p10-full-test.log`）；真实隔离 IT `ProcessDocumentSyncIT`、`ProcessKnowledgeRedisIT`、`ProcessGuardIT`、`ProcessKnowledgeSeedIT`、`ProcessKnowledgeEvaluationIT` 均 1/1 通过（完整 Maven 日志 `p4-process-sync-it.log`、`p6-redis-it.log`、`p8-guard-it.log`、`p9-seed-it.log`、`p10-evaluation.log`）。

### 复审最终结论

- 初审 P0、P1 及复审新发现的 P1 全部修复并补测试/真实证据；复审剩余 P2 已按优先级处理或如实记录为遗留风险，无未修复的 P0/P1 阻塞项。
- 真实评测与全量回归通过；开发主库/ES 正式初始化与完整真实采购库表端到端仍为待授权/未验证项，未标记为通过。
