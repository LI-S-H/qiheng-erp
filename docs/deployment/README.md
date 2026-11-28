# 部署与运维

- [本地开发环境](local.md)：前后端和隔离基础服务的准备。
- [Linux Docker 部署](docker.md)：在 Ubuntu 使用 Docker Compose 手动部署和验证。
- [配置与敏感信息](configuration.md)：配置名称、用途及保护要求。
- [数据库资料入口](../database/README.md)：区分结构、历史迁移、数据修复及模拟数据。

已依据提供的结构生成[空测试库初始化文件](../database/init/README.md)，并在隔离数据库验证；其中测试账号不适用于生产。历史导出或 SQL 清单不能当作批量执行的初始化方案，既有数据库升级需另行设计。
