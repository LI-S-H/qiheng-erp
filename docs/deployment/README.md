# 部署与运维

- [本地开发环境](local.md)：前后端和隔离基础服务的准备。
- [Linux Docker 部署](docker.md)：在 Ubuntu 使用 Docker Compose 手动部署和验证。
- [配置与敏感信息](configuration.md)：配置名称、用途及保护要求。
- [数据库资料入口](../database/README.md)：区分结构、历史迁移、数据修复及模拟数据。

已依据提供的结构生成[空测试库初始化文件](../database/init/README.md)，并在隔离数据库验证；其中测试账号不适用于生产。历史导出或 SQL 清单不能当作批量执行的初始化方案，既有数据库升级需另行设计。

## AI 业务知识初始化

基础初始化包含指标表。已有数据库按版本核对 [指标表](../database/sql/042_ai_metric.sql) 和 [指标初始数据](../database/sql/043_ai_metric_seed.sql)，避免覆盖已维护的口径。

启用领域检索前还需单独核对 [领域文档和知识块两张表](../plans/domain-rag-v1/schema.sql)，按 [知识层初始化清单](../modules/ai/knowledge/README.md) 准备模型和 ES 索引，将 [领域原文](../knowledge/domain/) 导入并核对 MySQL 和 ES。仅拉取代码不会自动迁移数据库或重建索引。SQL 公共规则与指标、领域知识的边界见 [迁移清单](../plans/domain-rag-v1/sql-knowledge-migration.md)。
