# P4 操作流程知识存储及索引同步

## 变更

- MySQL 单文档表 `ai_process_knowledge`：`knowledge_type`（PROCESS/OPERATION）、`process_code`、`operation_code`（PROCESS 为空串）、`name`、`aliases`（JSON）、`description`（检索/唯一向量化内容）、`content`（完整 Markdown）、`version`、`status`、`sync_status`、`sync_error`、时间字段；`(process_code, operation_code)` 唯一；不切块、不做多张流程/操作/规则表。
  - 新增 `docs/database/sql/044_ai_process_knowledge.sql`、同步更新 `docs/database/init/01-schema.sql`、`docs/database/schema/ai.md`、`docs/database/sql/README.md`；修改 docs/database 前已执行 `npm run preflight:frontend -- ai shared`（exit 0）。
  - 新增实体/Mapper `AiProcessKnowledge`、`AiProcessKnowledgeMapper`（显式字段、业务键查询、门禁精确启用规则查询、版本条件更新、重试扫描、分页/全量读取）。
- ES 独立索引：别名 `ai_process_knowledge`，初始物理索引 `ai_process_knowledge_v1`；Mapping 字段仅 `id/knowledgeType/name/aliases/description/embedding/version/status`，name/aliases/description 使用 IK（ik_max_word/ik_smart），embedding 为 1024 维 cosine dense_vector；`_meta` 记录 managed_by 与向量模型；ES 不存完整 Markdown。
  - `SearchProperties` 白名单与字段配置新增 `ai_process_knowledge`（`application-ai.yml`）。
- 新增 `AiProcessKnowledgeProperties` 与 `ProcessConfiguration`（开关、索引、embedding、query、retrieval、fusion、llm、context、sync；流程 LLM 默认复用领域/指标模型用户环境变量，不写死本机模型）。
- 新增 `ProcessIndexService`：
  - 初始化别名/物理索引与 mapping 契约校验；
  - 单文档同步仅对 description 生成向量（描述/模型未变化时复用向量；ES9 通过 `sourceExcludeVectors=false` 读取向量）；启用/停用/删除写投影或版本条件删除；旧版本任务不能覆盖新版本或宣告成功；写后对账一次修复机会；失败写回 FAILED/保留 PENDING 供重试；
  - 只读对账（缺失/多余/字段不一致/孤儿）；全量重建批量向量化写入新物理索引、校验数量与文档后轮换别名并保留 `_previous` 回滚别名；失败清理新索引且不切换；支持清理脱离别名的过期受管物理索引。
  - 复用 `EmbeddingService`（batch 8）、维度/有限/非零校验、Bulk、版本条件、索引对账与别名切换能力；`SearchDocumentService` 增加版本条件删除与读取向量方法。
- 新增 `ProcessDocumentService`：字段/Markdown/编码/别名校验、导入/更新幂等跳过与版本冲突保护、启停用/逻辑删除、FAILED 与超时 PENDING 重试（按最新版本同步）、初始化/重建/对账入口；启动不自动导入或重建。

## 验证

- 单元测试：`ProcessDocumentServiceTest` 3/3、`ProcessIndexServiceTest` 4/4、`ProcessConfigurationAssemblyTest` 2/2、`DomainConfigurationAssemblyTest` 2/2 通过。
- 隔离真实环境 IT：`ProcessDocumentSyncIT` 1/1 通过（真实 MySQL 13307 隔离随机库 + 真实 ES 9200 随机索引 + 真实 Ollama qwen3-embedding:0.6b）：`p4-process-sync-it.log`。覆盖初始化别名与 mapping 校验、导入/更新/幂等跳过/描述向量变化、停禁用/删除、旧版本竞争拒绝、FAILED 与超时 PENDING 重试、只读对账与孤儿报告、全量重建/别名轮换/previous 回滚别名、过期冗余索引清理；测试结束清理隔离库与索引。
