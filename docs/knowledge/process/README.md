# 操作流程知识文档

本目录为第三阶段操作流程知识（`ai_process_knowledge`）的权威 Markdown 来源，依据当前 ERP 实际 Controller、Service、状态枚举、校验和业务测试编写。

## 文档范围（40 篇）

- 流程文档 `knowledgeType: PROCESS`（8 篇）：采购订单、销售订单、采购退货、销售退货、入库、出库、库存调整、基础资料维护；每篇包含业务用途、完整状态机（Mermaid `stateDiagram-v2`）、状态含义与允许操作、状态转换条件、业务影响、关联模块及单据、异常情况和限制。
- 操作规则文档 `knowledgeType: OPERATION`（32 篇）：覆盖采购/销售订单与采购/销售退货的创建、修改、提交、审核、取消；入库/出库创建、确认、取消；库存调整创建、确认、取消；基础资料停用、删除、编辑。每篇包含操作目的、允许状态、操作前检查、操作影响、执行限制。

## Front matter 字段

| 字段 | 说明 |
|---|---|
| `knowledgeType` | `PROCESS` 或 `OPERATION` |
| `processCode` | 业务流程编码，如 `PURCHASE_ORDER`、`SALES_ORDER`、`PURCHASE_RETURN`、`SALES_RETURN`、`INBOUND`、`OUTBOUND`、`STOCK_ADJUST`、`MASTER_DATA` |
| `operationCode` | 操作编码（PROCESS 为空字符串，OPERATION 为 `CREATE/UPDATE/SUBMIT/APPROVE/CANCEL/CONFIRM/DISABLE/DELETE/EDIT` 等） |
| `name` | 流程/操作名称，用于展示与名称/别名精确检索 |
| `aliases` | 名称别名列表 |
| `description` | 向量化检索文本（仅该字段生成 1024 维向量，应概括业务用途与关键条件） |

正文为完整权威文档（不进入 ES，只存 MySQL `ai_process_knowledge.content`）。

## 校验与导入

- 文档结构与 Mermaid 状态机校验：`ProcessKnowledgeDocumentsTest`（读取真实枚举源码核对状态集合、校验 Mermaid 状态机声明状态与转换端点一致、必填章节完整、门禁写工具流程/操作齐全；当前为仓库内自定义语法校验，未引入外部 Mermaid CLI 解析器）。
- 隔离环境种子导入验证：`ProcessKnowledgeSeedIT` 在随机隔离 MySQL 库 + 随机 ES 索引 + 真实 Ollama embedding 中导入全部文档并校验对账与幂等；需环境变量 `ERP_PROCESS_REAL_IT=true`、`ERP_PROCESS_IT_URL/USERNAME/PASSWORD`、`ERP_SEARCH_ES_PASSWORD`，命令：

```powershell
cd erp-server
mvn -q -pl erp-ai -am "-Dtest=ProcessKnowledgeSeedIT" "-Dsurefire.failIfNoSpecifiedTests=false" test
```

- 开发库/ES 正式初始化需在获得明确授权后，通过受控种子入口或 `ProcessDocumentService.importDocument` 按本目录文档导入：设置 `erp.ai.process-knowledge.seed.enabled=true`（可选 `erp.ai.process-knowledge.seed.directory=docs/knowledge/process`）启动应用时由 `ProcessKnowledgeSeedRunner` 幂等导入并写 MySQL/ES 投影；默认关闭，不自动扫描或修改数据。导入前应备份 `ai_process_knowledge` 表与 `ai_process_knowledge` ES 别名对应索引，失败/回滚可停用开关并使用原索引/备份恢复。当前未修改开发主库或主索引，未覆盖任何已有数据。

## 智能体能力边界

ERP 页面/后端支持的操作不一定有对应智能体工具：当前智能体写工具仅覆盖采购订单、销售订单、采购退货、销售退货的草稿创建/修改/提交/取消及退货可退项查询；不包含审核通过、仓储入库/出库确认、库存调整或基础资料维护工具。最终业务正确性仍由后端权限、实时状态、版本、事务与幂等校验保证。
