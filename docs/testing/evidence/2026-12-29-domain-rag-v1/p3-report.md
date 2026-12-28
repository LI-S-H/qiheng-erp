# P3 两表同步实现与测试记录

- 新增领域配置 `AiDomainKnowledgeProperties`、实体/Mapper `AiDomainDocument`/`AiDomainChunk`、`DomainChunkDiff`、`DomainIndexSchema`、`DomainIndexService`、`DomainDocumentService`、同步/对账报告。
- MySQL 两表使用 `docs/plans/domain-rag-v1/schema.sql` 隔离测试库创建；ES 使用 `docs/plans/domain-rag-v1/index.json` 等价严格 mapping 的随机隔离别名，结束清理。
- 单元测试：`DomainChunkDiffTest` 3/3 通过，覆盖同 Hash 多重集合、同路径优先、父/可检索分组不交叉、父 ID 变化保留子 ID、仅删失效块。
- 真实隔离 IT：`DomainDocumentSyncIT`（`ERP_DOMAIN_REAL_IT=true`，`ERP_DOMAIN_IT_URL/USERNAME/PASSWORD`，`ERP_SEARCH_ES_PASSWORD`，真实 MySQL + ES）3/3 通过：
  - 首次导入生成 PENDING 事务、向量化、ES 写入、refresh 对账后 SUCCESS；无变动重入跳过且版本不变；
  - 正文修改按 Hash 删旧加新，未变块保留 ID；父块正文变化时旧父删除、保留子块 ID 并 patch parentId，ES 对账干净；
  - 位置移动保留块 ID；删除章节同步删 ES；停用清空 ES 但保留 MySQL，重新启用从 MySQL 恢复；逻辑删除清空 ES；
  - 模拟部分 Bulk 失败写 FAILED，retryFailed 从两端重算恢复 SUCCESS；模拟进程中断留下的超时 PENDING 可恢复；
  - 乱序旧版本任务被版本条件拒绝且不覆盖新版本；人为注入 ES 残留由只读对账检出并由同步修复；
  - 全量重建创建新物理索引、校验后切别名并保留旧物理索引作为回退入口；只读对账全部 clean。
- 依赖说明：`SearchTermQueryService` 增量增加 exists 对账方法；未修改现有指标层未提交改动。
