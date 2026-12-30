# 流程知识第二轮六项修复与验证报告

- 基线提交：`1d2ebe2f`（第一轮 P0～P10 完成）
- 本轮范围：仅修改 `erp-search`、`erp-ai` 代码、测试及本独立证据目录；未修改 `docs/knowledge/process`（另一位 AI 并发修改）、未触碰开发主库/主索引、未覆盖原 P10 证据目录 `docs/testing/evidence/2026-12-30-process-knowledge-v1`。

## 一、逐项实现与验证

### 1. 指标/领域知识刷新预算准入
- 实现位置：
  - `erp-search` 无；`erp-ai`：`agent/knowledge/budget/MetricKnowledgeAssembler.java`、`DomainKnowledgeAssembler.java`、`ProcessKnowledgeAssembler.java`
  - `agent/knowledge/renderer/MetricKnowledgeRenderer.java`、`DomainKnowledgeRenderer.java`（增加 `listedHintIds` 结构化返回，旧构造保持兼容）
  - `agent/knowledge/context/MetricKnowledgeRuntime.java`（`omittedHints()` 只读观测）
  - `agent/knowledge/hook/KnowledgeOmissionStateHook.java`（与已有 Checkpoint 内容归一化比较，内容一致不重复写状态）
- 行为：刷新已有知识也重新按 Renderer 实际 `includedIds` 收敛；放不下不保留旧版；省略提示按 ID+版本去重；复核失败保留原 Checkpoint；覆盖父块替换、单条超限、跨轮 `revalidate` 重新核算与预算释放清理。
- 测试：`KnowledgeAdmissionTest` 8/8 通过（含新增刷新/版本去重/恢复/预算释放/父块回退/极小预算/底层字符串键状态测试）。

### 2. 隔离真实采购创建全链路
- 实现/测试位置：
  - 新增 `erp-ai/src/test/java/com/qiheng/erp/ai/business/order/confirmation/OrderConfirmationPurchaseChainIT.java`
  - `business/order/confirmation/OrderConfirmationService.java`（修复真实 `RedisSaver` 下 `CompiledGraph.updateState` 生成新 Checkpoint ID 后仍用旧 ID 写入失败的问题；恢复确认路径清理预算满临时门禁凭证并写回清理后状态）
  - `agent/knowledge/guard/ProcessGuardResult.java`、`ProcessKnowledgeGuard.java`（预算满复用临时凭证时 `temporaryProvided=true`）
- 真实组件：随机隔离 MySQL 库与真实表（`supplier`、`warehouse`、`product`、`supplier_product`、`purchase_order`、`purchase_order_item`、`inbound_bill`、`biz_operation_receipt`、`ai_process_knowledge`、`ai_agent_trace`）、真实 `PurchaseOrderServiceImpl`/`PurchaseOrderItemServiceImpl`（真实 MyBatis-Plus/MPJ Mapper）、真实 `BizOperationReceiptStore`、真实 `ProcessKnowledgeGuard`、真实 `RedisSaver`/Redisson、真实事务。
- 替身组件：模型 `ChatModel`、会话锁/恢复端口 `AgentRunResumePort`（仅测试编排替身）、`LoginUserService`/`AiConversationMapper`/`ConversationMessageStore`、单号生成器 `BillNoGenerator`、外部事件/评分端口、退货汇总端口。
- 验证场景与断言（真实日志 `round2-purchase-chain-it.log`，通过 1/1，耗时 6.082s）：
  - 缺规则阻断：`purchase_order`/`purchase_order_item`/`biz_operation_receipt` 均为 0，Trace `allowed=false, executed=false, outcome=BLOCKED`；
  - 补规则首次确认：门禁返回规则并准入，采购表仍为 0；
  - 规则准入后人工确认：订单 1、明细 1、回执 1；回执含 `business_id` 与 `finalParams`；Trace `stage=confirmation_direct, allowed=true, executed=true, outcome=CREATED`；
  - 重复确认：返回 `ALREADY_CONFIRMED`，订单/明细/回执仍为 1，Trace 不重复增加；
  - 确认恢复（业务已成功有回执但 Checkpoint 仍待确认）：复用回执，订单/明细/回执仍为 2（不新增），Trace `stage=confirmation_recovery, executed=true, outcome=RECOVERED_RECEIPT, recoveredReceipt=true`；
  - 无 `purchase:create` 权限：抛出 `BizException`，无采购表/回执/Trace 增量；
  - 驳回：返回 `REJECTED`，无采购表/回执/Trace 增量。

### 3. 统一本地 GPU 并发控制
- 实现位置：
  - 新增 `erp-search/src/main/java/com/qiheng/erp/search/gpu/LocalGpuConcurrency.java`（公平 Semaphore、同线程重入计数、ownerThread 跨线程关闭释放、`synchronized` 原子计数、超时/中断/异常路径关闭租约）
  - `erp-search`：`OllamaEmbeddingModel.java`、`OllamaRerankService.java`
  - `erp-ai`：`OllamaMetricExtractor.java`、`DomainOllamaClient.java`、`ProcessOllamaClient.java`
  - 所有客户端排队后按统一 deadline 的剩余时间计算 HTTP 超时，剩余不足直接失败并释放许可。
- 测试：`LocalGpuConcurrencyTest` 9/9（公平排队、超时、中断、重入、异常释放、重复关闭、跨线程关闭、乱序关闭）；`SharedGpuGateClientsTest` 4/4（三个 2B 客户端与 embedding/rerank 共用闸门排队超时、HTTP 500 后许可释放、同线程嵌套调用不死锁）。

### 4. 流程前置可配置整体 5 秒预算
- 实现位置：
  - 新增 `erp-ai/.../capability/knowledge/process/ProcessPrepareDeadline.java`
  - `infrastructure/config/properties/AiProcessKnowledgeProperties.java`（`Query.prepareTimeoutMs` 默认 5000，保留旧 2 参构造）
  - `resources/application-ai.yml`（`ERP_AI_PROCESS_QUERY_PREPARE_TIMEOUT_MS:5000`）
  - `ProcessKnowledgeService.java`（统一整体 deadline、`ExecutorService.submit` 可中断 Future、超时/中断取消后台线程、`stateReplace=false` 降级、检索 warnings 合并、阶段耗时记录）
  - `ProcessQueryRewriter.java`（模型超时取剩余预算，耗尽降级原句）
  - `ProcessRetrievalService.java`（关键词/向量路由按剩余预算、embedding 可中断限时、每条向量路由重新计算超时）
  - `ProcessTurnTrace.java`（新增 `StageTiming(recheckMillis, loadMillis)`，旧构造兼容）
  - `MainAgentService.java`（准备与恢复复核入口使用 `startDeadline()`）
- 行为：覆盖会话复核、GPU 排队/模型、检索、MySQL 回查；降级不替换有效 Checkpoint，写门禁仍从 MySQL/运行时校验且降级 `persistState=false` 不清理省略记录。
- 测试：`ProcessKnowledgeServiceTest` 8/8（慢改写超时并断言后台线程被中断、fake clock 触发检索后超时保留已复核上下文并合并 warnings、恢复复核超时）；`ProcessQueryRewriterTest` 4/4（过期预算不调用模型）；`ProcessRetrievalServiceTest` 7/7（过期预算跳过 ES/embedding）；`MainAgentServiceProcessTest` 3/3；`ProcessKnowledgeGuardHookTest` 4/4（降级不覆盖 State 且不清理 omission）。

### 5. OrderConfirmationService 直写/确认恢复 PROCESS_GUARD Trace
- 实现位置：
  - `OrderConfirmationService.java`（新增可选 `AiAgentTraceMapper` 构造注入；直写/恢复路径各记录一次 `PROCESS_GUARD`，字段含 stage、guardChecked、allowed、status、executed、outcome、processCode/operationCode、temporaryProvided、admittedIds、contentTokens、warnings、uncertain、orderNo/recoveredReceipt；未检查门禁记录 `allowed=null, status=NOT_CHECKED, guardChecked=false` 不伪造放行）
  - `agent/main/config/MainAgentConfiguration.java`（注入 `traceMapper`）
- 行为：直写成功 `executed=true, outcome=CREATED`；阻断 `executed=false, outcome=BLOCKED`；结果未知 `outcome=RESULT_UNKNOWN, uncertain=true`；恢复完成 `executed=true, outcome=COMPLETED_RULES_UPDATED/COMPLETED` 不谎报未执行；重复确认不重复追加 Trace。
- 测试：`OrderConfirmationServiceTest` 12/12（新增直写成功/阻断、已有回执恢复 Trace 与 `consumeTemp` 验证）；真实采购链路 IT 验证实际 Redis/MySQL Trace 落表。

### 6. 修正评测耗时统计
- 实现位置：
  - `ProcessKnowledgeEvaluationIT.java`：同一请求窗口采集改写/检索/复核/回载/准入/渲染/整轮；`runFinalPipeline` 将最终渲染纳入计时窗口；新增首请求 cold 采样（在独立对照调用之前），随后 9 个 warm 最终管线请求；A-E 检索对照与独立 rewrite 调用单独计时；逐题表与汇总统一用整轮 `finalTotalMillis`
  - `ProcessKnowledgeRuntime.java`（新增 `renderMillis()` 观测最终渲染耗时，兼容旧行为）
  - 证据输出：本目录 `process-evaluation.json`、`process-evaluation.md`（不覆盖原 P10 文件）
- 验证数据（真实模型 `qwen3.5:2b-erp-24k`，随机 MySQL+ES 索引+Ollama，9 题 + 真实冷启动 1 次；日志 `round2-evaluation-it.log`，通过 1/1，34.17s）：
  - 最终管线冷启动（1 样本）：改写 4584/4584ms，检索 321/321ms，回查 0/0ms，正文回载 46/46ms，准入 22/22ms，渲染 0/0ms，整轮 4990/4990ms（P50/P95）
  - 最终管线暖态（9 样本）：改写 683/862ms，检索 49/174ms，回查 0/0ms，正文回载 9/12ms，准入 3/6ms，渲染 0/1ms，整轮 745/939ms
  - 独立对照 rewrite（9 样本，单独计时）：P50 771ms / P95 932ms；独立 retrieval：P50 64ms / P95 349ms
  - 质量指标与 P10 口径一致（必须知识 18/18、新增相关 28/150、重复注入率 0.0）。

## 二、独立审核与复审

- 第一轮独立只读审核发现 4 项 P1（流程 Future 取消未中断、GPU 队列+发送超时未合并、确认恢复未清理临时门禁凭证、评测准入/渲染/整轮窗口与逐题口径错位）及若干 P2；已全部修复并补测。
- 复审结论：无剩余 P0/P1；后续又按复审意见修复了 `KnowledgeOmissionStateHook` 字符串键归一化、`LocalGpuConcurrency` 原子计数与乱序重入关闭。
- 剩余 P2（未影响验收）：渲染亚毫秒被毫秒截断显示为 0；真实采购链路 IT 未直接覆盖“预算满临时凭证 + Checkpoint 写失败重试”组合；跨线程持锁等待子线程拿锁的调用约定仍需开发避免；替换 embedding 实现时需保持可中断响应。

## 三、全量回归与环境约束

- 全量：`mvn -pl erp-search,erp-ai -am test` 通过，`erp-search` 67/0/0，`erp-ai` 1031（28 skipped）/0/0、BUILD SUCCESS；日志 `round2-full-test.log`。
- 真实隔离：`OrderConfirmationPurchaseChainIT` 1/1、`ProcessKnowledgeEvaluationIT` 1/1 通过；随机 MySQL 库与 ES 索引均在测试后清理。
- 未触碰：`docs/knowledge/process` 并发修改、开发主库与主索引、原 P10 证据目录、共享 Ollama 模型进程。

## 四、回滚方式

- 代码回滚：本轮分功能提交后，可用 `git revert <对应提交>`（或整体回退到基线 `1d2ebe2f`，保留另一位 AI 的文档改动不要整体 `reset --hard`）。
- 数据回滚：本轮未修改开发主库/主索引/配置模板；真实 IT 使用随机隔离库与随机索引并已清理；若异常残留，仅删除以 `erp_purchase_chain_it_`、`erp_process_eval_it_` 前缀的临时库和对应随机 ES 索引即可。
- 新证据目录可独立删除，不影响运行代码；旧 P10 证据保持不变。
