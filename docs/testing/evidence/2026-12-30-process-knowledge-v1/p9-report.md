# P9 实际知识文档

## 变更

- 新增 `docs/knowledge/process/` 操作流程知识文档共 40 篇（含 `README.md` 说明）：
  - 流程文档 8 篇（`PROCESS`）：采购订单流程、销售订单流程、采购退货流程、销售退货流程、入库业务流程、出库业务流程、库存调整流程、基础资料维护流程；均包含业务用途、Mermaid `stateDiagram-v2` 完整状态机、状态含义与允许操作、状态转换条件、业务影响、相关模块及单据、异常限制。
  - 操作规则文档 32 篇（`OPERATION`）：采购/销售订单与采购/销售退货的创建、修改、提交、审核、取消；入库/出库创建、确认、取消；库存调整创建、确认、取消；基础资料停用、删除、编辑；均包含操作目的、允许状态、操作前检查、操作影响、执行限制。
  - 文档依据实际代码核对：`PurchaseOrderStatus`/`SalesOrderStatus`/`ReturnStatus`/`StockBillStatus`、对应 Controller/ServiceImpl、来源 Provider、仓储预占与确认逻辑、基础资料停用删除限制及已有业务测试；明确标注 ERP 不支持的操作（采购/销售订单删除、反审核、驳回状态、独立盘点单/调拨单/直接改库存、确认后红冲等）、实现缺口（通用编辑接口可绕过部分停用校验）及智能体工具边界（AI 仅支持订单/退货草稿创建修改提交取消与可退项查询，不支持审核、仓储确认、库存调整、基础资料维护）。
- 文档 front matter 统一包含 `knowledgeType/processCode/operationCode/name/aliases/description`（仅 `description` 参与向量化），与 `ProcessDocumentService` 导入模型一致。
- 新增测试工具 `ProcessKnowledgeDocLoader` 与 `ProcessKnowledgeDocumentsTest`：校验文档数量、业务键唯一、必填章节、front matter、门禁绑定写工具操作全覆盖、Mermaid 代码块配对与状态机语法（声明状态/转换端点一致），并核对外部状态集合与真实状态枚举完全一致；确保采购/销售订单流程不含独立驳回状态。
- 新增 `ProcessKnowledgeSeedIT`（隔离真实 MySQL + 随机 ES 索引 + 真实 Ollama embedding 种子导入）：导入全部 40 篇文档、核对数据库行数与同步状态 SUCCESS、只读对账全部 clean、重复导入幂等跳过；不触碰开发主库或主索引。
- 新增 `docs/knowledge/process/README.md`：说明文档范围、front matter 字段、校验/种子导入命令及“开发库/ES 正式初始化需另行授权、当前未执行”的边界。

## 验证

- `ProcessKnowledgeDocumentsTest` 2/2 通过（文档结构/Mermaid/真实状态枚举一致性）。
- `ProcessKnowledgeSeedIT` 1/1 通过（隔离真实 MySQL+ES+Ollama，日志 `p9-seed-it.log`）。
- P9 全量回归 `mvn -pl erp-search,erp-ai -am test` exit 0：erp-search 64/0/0，erp-ai 1077（28 skipped）/0/0，日志 `p9-full-test.log`。
- 未执行开发库/ES 主数据初始化（需用户明确授权范围后执行，当前未修改开发主库、主索引或任何已有数据）。
