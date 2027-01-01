# 空测试库初始化

本目录依据 2026-11-21 数据库结构并合并后续变更整理，适用于 **MySQL 8 空测试库**。建表 SQL 不包含 `DROP TABLE`，但 MySQL DDL 会隐式提交，失败后可能留下部分表；不可用于覆盖已有业务库，也不能作为既有库升级方案。

| 文件 | 内容 |
|---|---|
| [01-schema.sql](01-schema.sql) | 42 张表的建表、主键、索引及检查约束，无业务数据。 |
| [02-system-demo.sql](02-system-demo.sql) | 部门、权限、角色、测试用户及角色关联，保留提供的测试记录和密码哈希。 |
| [03-ai-metadata.sql](03-ai-metadata.sql) | AI 取数元数据：登记允许 AI 查询的 20 张表和 389 个字段。**不导入时 AI 取数会返回 `DATA_ACCESS_DENIED`**；文件可重复执行，导入前会清空这两张元数据表。它不包含 `ai_data_table_relation` 的关系数据。 |
| [04-ai-metric-seed.sql](04-ai-metric-seed.sql) | AI 指标知识初始目录：写入 55 条指标定义（1001 库存周转率待业务确认，`status=0`；其余启用）。可重复执行，已有数据不覆盖。 |

领域检索另需执行[领域知识建表脚本](../../plans/domain-rag-v1/schema.sql)，新增文档和知识块两张表，不计入上述 42 张基础表。导入顺序与检索检查见[知识层初始化](../../modules/ai/knowledge/README.md#初始化与运行资源说明)。

系统数据由提供者确认全部为虚构测试数据，初始密码统一为 `123456`；本次尚未通过登录接口逐个核对密码。**这些账号和密码只供隔离测试，不能用于生产；正式环境需要另行制定账号初始化及密码管理方案。**

空库结构已包含 AI 经验来源任务字段、经验目录摘要表、经验提取任务状态表及相应索引，也包含 `ai_metric` 指标知识目录表；指标初始数据由 `04-ai-metric-seed.sql` 导入。已有数据库需要先备份，再单独审阅 [经验任务状态增量脚本](../sql/039_ai_experience_task.sql) 和 [指标表增量脚本](../sql/042_ai_metric.sql)；经验脚本不回填历史任务或修改已有经验，指标表脚本执行前需确认不存在同名表。项目只提供空库学习和演示流程。

2026-12-05 起，`ai_agent_experience` 不再保留逻辑删除列。已有库需先备份并清理 `deleted = 1` 的历史数据，再执行 [删除逻辑删除列脚本](../sql/040_drop_ai_experience_deleted.sql)；该脚本不可重复执行，删除列前请确认应用已使用新版本。

## 导入顺序

1. 创建并选择专用空数据库，设置与目标环境兼容的字符集；准备具有该库所需权限的导入账号。
2. 按顺序执行 `01-schema.sql`、`02-system-demo.sql`、`03-ai-metadata.sql` 和 `04-ai-metric-seed.sql`。例如在 Linux shell 中，从本目录执行（变量由操作者在私有环境配置，密码由客户端交互输入）：

   ```bash
   mysql --user "$DB_USER" --password "$DB_NAME" < 01-schema.sql
   mysql --user "$DB_USER" --password "$DB_NAME" < 02-system-demo.sql
   mysql --user "$DB_USER" --password "$DB_NAME" < 03-ai-metadata.sql
   mysql --user "$DB_USER" --password "$DB_NAME" < 04-ai-metric-seed.sql
   ```

3. 如需演示业务，使用 [模拟数据包](../demo-data/README.md)进行导入、业务规则检查和 Redis 编号序列同步；不需要演示数据时跳过。导入演示数据后仍保留元数据，不会被覆盖。包内 `ai-demo/` 还提供 AI 会话演示数据（会话、经验与业务图谱关系），导入顺序见该目录说明。
4. 按目标环境校正供应商评分并完成登录、权限、业务接口和数据检查后，再开放业务写入。

如使用 Docker 发布脚本的 `import-db`，它接收一个 SQL 文件。可在**可信私有目录**将上述四个文件按顺序合并成一个临时 SQL 文件后导入，并遵循 [Linux Docker 部署说明](../../deployment/docker.md)。失败时先审查数据库状态，不盲目重试或覆盖数据。

## 已完成的验证与边界

此前的隔离 MySQL 8 验证使用了旧版结构并导入模拟数据，36 项模拟数据规则检查通过，Redis 序列同步完成。当前结构包含 42 张表；应在目标环境重新验证导入与数据规则。

以上验证不代表全部登录、权限和业务接口已逐项测试，也不代表已适配生产环境。应用发布与数据库升级、备份恢复应分别设计。
