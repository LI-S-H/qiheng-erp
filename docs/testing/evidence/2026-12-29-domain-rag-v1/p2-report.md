# P2 公共检索能力实现与测试记录

- 新增 `EmbeddingService`、`OllamaEmbeddingModel`（实现 Spring AI EmbeddingModel，Ollama `/api/embed`）、`SpringAiEmbeddingService`（batch=8、顺序/维度/有限/非零校验）。
- 新增 `VectorSearchRequest`、`VectorSearchService`（复用 ElasticsearchClient/SearchScope/SearchProperties，kNN 过滤，默认排除 embedding 字段）、`SearchDocumentPatchService`（低层 _bulk NDJSON 显式写入 null）、`SearchTermQueryService`（按 documentId term 对账）。
- 单元测试：`OllamaEmbeddingModelTest` 4/4 通过，覆盖批量顺序、直传正文、返回条数/维度/零向量/非数值/空输入、HTTP 异常、超时、batch=8 顺序。
- 真实 IT：`DomainSearchInfrastructureIT`（`ERP_DOMAIN_REAL_IT=true`，隔离随机索引并在结束后删除）2/2 通过：
  - 真实 qwen3-embedding:0.6b 批量返回 1024 维且同批不同正文向量不同；
  - 按 docs/plans/domain-rag-v1/index.json 创建索引，IK 中文 BM25 命中“采购退货 库存预占”；
  - kNN 命中最近正文且返回 source 不含 embedding；显式请求 embedding 也会剔除；
  - 批量局部更新 parentId=null/domain=sales 后内容保留，再次 kNN 仍命中，确认向量未被覆盖；
  - documentId term 对账返回 3 条；授权拒绝返回空；非法零向量/非法索引拒绝；向量入口异常后旧 BM25 仍正常。
- 旧回归：erp-search 原有 SearchService/SearchDocumentService/RrfFusion 等测试通过。
- 依赖说明：erp-search/pom.xml 原有指标层未提交改动之上增加了 CommonMark 0.22.0、GFM Tables 与 spring-ai-model/commons 依赖，按约束未提交他人未提交模块文件。
