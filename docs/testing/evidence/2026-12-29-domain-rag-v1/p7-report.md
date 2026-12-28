# P7 验收报告（阶段记录）

## 开发首批只读核对（未写入/未导入/未重建/未清理）

命令：`mvn -pl erp-ai -am test -Dtest=DomainFirstBatchReadOnlyIT -Dsurefire.failIfNoSpecifiedTests=false`（环境：`ERP_DOMAIN_FIRST_BATCH_CHECK=true`、`ERP_DOMAIN_REAL_IT=true`、`ERP_DOMAIN_DEV_DB_URL/USERNAME/PASSWORD`、`ERP_SEARCH_ES_PASSWORD`）。
证据：`p7-first-batch-readonly.md`。

- MySQL：`ai_domain_document` 30 篇、可服务 30；`ai_domain_chunk` 132 块（父块 30、可检索块 102）；Hash 不一致 0，父块嵌套/孤儿/跨文档/父引用非父块问题 0。
- ES：别名 `ai_domain_knowledge` 指向 `ai_domain_knowledge_v1`；实际可检索文档 102，向量存在 102；与 MySQL 可检索块的 `chunkId/documentId/parentId/content/contentHash/domain/status/embeddingModel` 完全一致，无缺失、多余、错配。
- 真实召回抽样（本地 `qwen3.5:2b-erp-10k` + `qwen3-embedding:0.6b` + ES）：
  - “仓库还压着很多货，为什么采购还一直补”：needRetrieval=true，四路无失败，通过 8 个块，包含 `02-warehouse.md`、`30-analysis.md`、`06-warehouse.md`、`07-purchase.md` 等；
  - “供应商这边呢？”带上一轮历史：needRetrieval=true，四路无失败，通过 5 个块，包含 `10-purchase.md`、`02-warehouse.md`、`30-analysis.md` 等；
  - “给供货商退的货怎么还占库存”：needRetrieval=true，四路无失败，通过 `21-return.md`（采购退货实际预占）及 `06-warehouse.md`；
  - “查昨天销售额”：needRetrieval=false、rewrittenQuery=null、degraded=false。

## 固定语料/独立题集评测

命令：`mvn -pl erp-ai -am test -Dtest=DomainEvaluationIT -Dsurefire.failIfNoSpecifiedTests=false`，证据：`p7-evaluation.md`。
8 道业务题 + 1 道纯取数题（人工标签按文档主题）；Top5 指标：

| 方案 | Recall@5 | StrictPrecision@5 | 明显无关比例 | MRR | 重复率 | 语义规则完整率 |
|---|---:|---:|---:|---:|---:|---:|
| E 评分综合过滤 | 0.938 | 0.650 | 0.350 | 1.000 | 0.000 | 0.875 |
| A 原句 BM25 | 0.625 | 0.450 | 0.550 | 0.750 | 0.000 | 0.500 |
| B 原句向量 | 0.938 | 0.600 | 0.400 | 1.000 | 0.000 | 0.875 |
| C 原句双路 RRF | 0.875 | 0.625 | 0.375 | 0.938 | 0.000 | 0.750 |
| D 四路 RRF | 0.938 | 0.625 | 0.375 | 1.000 | 0.000 | 0.875 |

- 检索总耗时（不含改写调用）中位数约 4565ms、P95 约 4681ms；2B 评分中位数约 4467ms、P95 约 4553ms（本地 2B 冷/暖与排队未单独分段，GPU 显存未采样，列未验证项）。
- 提示词快照：query SHA-256 `94f26f2023e60f9434681843c935a5040393a70631a181a091a290bea83c5458`，rerank `881ee31a61f15266bdfdc8587b84b7d2b45e88350ba283b2e08aa50ad646e822`；两套职责独立，真实模型协议和方向区分已在 `DomainRetrievalModelIT` 通过。

## 原 resources/knowledge 归属核对

- 实际依赖：`AuthorizedKnowledgeProvider.provide(permissions)` → `SqlNodeSupport.refreshAuthorization` 写入 `work["knowledge"]` 供 SQL 生成/检查节点使用。
- `shared.md` 与模块文档主要是 SQL 表名/字段语义、状态枚举、逻辑删除、单号与取数流程规则；本次领域层提供业务概念解释、原因、管理建议与跨模块知识，尚未覆盖这些 SQL/流程硬规则，因此按契约保留整个 resources/knowledge 目录不删不改，未做迁移删除；现有 SQL/指标回归测试通过。
- `AuthorizedKnowledgeProvider` 不反向依赖领域层；指标 Map 与领域 Map 独立。

## 全量回归与真实联调命令

1. `mvn -pl erp-search,erp-ai -am test`（审核修复后）：erp-search 56 个测试通过；erp-ai 913 个测试通过，0 失败，26 个既有环境开关测试跳过（非本次引入）。
2. 显式真实 IT（环境 `ERP_DOMAIN_REAL_IT=true`、`ERP_DOMAIN_REDIS_TEST=true`、`ERP_DOMAIN_FIRST_BATCH_CHECK=true`、`ERP_DOMAIN_IT_URL/USERNAME/PASSWORD`、`ERP_DOMAIN_DEV_DB_URL/USERNAME/PASSWORD`、`ERP_SEARCH_ES_PASSWORD`）：
   - `DomainSearchInfrastructureIT` 2/2（真实 Embedding 1024、IK、kNN、局部更新、对账）
   - `DomainRetrievalModelIT` 2/2（真实 2B 提示词、四路检索与评分）
   - `DomainDocumentSyncIT` 3/3（隔离 MySQL/ES 增删改、失败重试、版本竞争、重建回退）
   - `DomainContextRedisTest` 2/2（真实 RedisSaver 往返与并发隔离）
   - `DomainTraceMySqlIT` 1/1（真实 MySQL DOMAIN_RETRIEVAL/DOMAIN_INJECTION 流水）
   - `DomainFirstBatchReadOnlyIT` 1/1、`DomainEvaluationIT` 1/1
   合计 10/10 通过（均为真实服务；隔离测试库/索引已清理，开发首批只读核对未写入）。
3. 前端门禁：每次提交前运行 `npm run check:openapi` 与 `npm run build` 均通过；本次无前端文件改动。

## 依赖、未提交与阻塞记录

- 依赖他人未提交的指标/公共检索层基线：`erp-server/erp-search` 整体及 `erp-server/pom.xml`、`erp-ai/pom.xml`、`application-ai.yml` 的指标配置等基线改动；`erp-search/pom.xml` 中本次新增的 CommonMark/GFM Tables/spring-ai-model 依赖因该文件未跟踪无法单独提交，保留在工作区。
- 无法在不夹带他人指标层代码的前提下提交的共享集成文件（含本次领域集成改动，保留工作区）：`MainAgentService.java`、`MainAgentConfiguration.java`、`AnalysisAgentService.java`、`AnalysisCommand.java`、`AnalysisTool.java`、`AnalysisAgentConfiguration.java`、`application-ai.yml`。这些文件在干净 HEAD 上需指标层先落地后才能独立构建；在工作区已真实编译、全量测试及真实 IT 通过。
- 已提交的独立改动包括 `AiPropertiesConfiguration`（仅 Domain 属性注册），`TrustedToolContextInterceptor`、`ContextCompressionHook`、`AgentRunRecorder`、`ToolJsonInterceptor` 的领域独立增量（未夹带指标差异）。
- 未验证项：未调用生产 DeepSeek 主模型跑完整 HTTP 用户会话（主/分析注入、工具与审批逻辑已通过带真实工具/状态/Redis/MySQL/本地 2B 的集成测试）；GPU 显存未采样；生产部署配置未修改。

## 独立审核与提交清单

- 独立审核已完成两路只读复审（方案符合性/测试与质量），高/中问题已修复并追加提交 `10f776b5 fix: 修复领域知识重建回滚、长表切片与预算边界问题`；记录见 `p7-review-fixes.md`。
- 提交清单（按时间顺序）：`9482596c` P1 切片解析、`4a6bd3fb` P2 向量/kNN/patch、`f24e0a3b` P3 两表同步与对账、`9160578f` P4 提示词/四路/评分、`acb4fab0` P5 状态/升级/渲染、`d7c324e0` P6 工具/Agent 接入、`01549658` P7 只读核对与评测、`10f776b5` 审核修复。
- 修复后复测：全量单元测试 erp-search 56 + erp-ai 913 通过；显式真实 IT 9/9（SearchInfra 2、RetrievalModel 2、DocumentSync 3、Redis 2、TraceMySql 1、FirstBatchReadOnly 1 中的对应测试）及 EvaluationIT 1/1 通过。

## 回滚办法

- 代码：按依赖逆序 `git revert 10f776b5 01549658 d7c324e0 acb4fab0 9160578f f24e0a3b 4a6bd3fb 9482596c`；不实际执行回滚，需用户确认。
- 共享集成未提交改动与 `erp-search/pom.xml` 依赖改动保留在工作区，回滚需人工还原；关闭 `erp.ai.domain-knowledge.enabled=false`（配置生效后）即可回到既有指标路径。
- 数据：本次未修改开发主 MySQL、ES 首批索引和本地连接凭据；Git 回滚不会恢复任何数据库/索引数据。隔离测试库/索引由测试临时创建并清理；开发首批如需回退应由数据负责人单独处理，本功能不自动删除或重建。
