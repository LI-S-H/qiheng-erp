# SQL 查询

[项目首页](../../../README.md) / [模块总览](../README.md) / [AI 智能体](README.md) / SQL 查询

## 模块概述

SQL 查询模块解决的核心问题是：**让智能体拿到实时业务事实，但绝不把生产数据库的写权限和全表结构直接暴露给大模型**。

主智能体或分析智能体通过工具 `query_sql_data` 提交一次明确的只读取数需求（`goal`、`dataRequirement`，可选粒度 `grain`、期望字段 `expectedFields` 和用途 `purpose`），由独立的 SQL 状态图完成 Schema 准备、SQL 生成、守卫校验、只读执行与结果检查，最终把结果发布为**带完整性状态的数据集（Dataset）**，供后续读取、分析或报告引用。

## SQL 查询子图

`SqlGraph` 由四个节点组成（使用独立的 `flashChatModel` 模型副本生成结构化 JSON 输出）：

```mermaid
flowchart TB
    Start([开始]) --> Prepare["prepare 节点<br/>校验会话归属与权限，装配授权 Schema"]
    Prepare -->|"可生成"| Generate["generate 节点<br/>用 flash 模型生成候选 SQL"]
    Prepare -->|"条件不足：end"| End([结束])

    Generate -->|"待执行：execute"| Execute["execute 节点<br/>Druid 守卫检查 + 只读连接池执行"]
    Generate -->|"条件不足：end"| End
    Generate -->|"输出格式问题：retry"| Retry["重试计数 +1（默认上限 5 次）"]
    Retry --> Generate

    Execute -->|"执行成功"| Inspect["inspect 节点<br/>模型核对结果是否满足需求"]
    Execute -->|"SQL 报错可修复：retry"| Retry
    Execute -->|"超时/超行数上限：end"| End

    Inspect -->|"满足需求：end"| End
    Inspect -->|"需重查：retry"| Retry
```

- **模型与并发**：子图运行在独立有界线程池（默认工作线程 `8`、队列容量 `8`、整图超时 `600` 秒，排队等待时间也计入整体超时，见 `erp.ai.sql.graph.*`）。重试上限由 `erp.ai.sql.graph.max-attempts` 控制，默认 `5` 次。
- **指标知识的接入**：SQL 子图自身不调用指标检索服务；它通过 `SqlQueryTool` 接收主会话传下来的 `MetricKnowledgeRuntime.forAgent(AGENT_SQL)`，`SqlNodeSupport` 借助 `CommonKnowledgeProvider` 取出按 SQL 视角渲染的指标取数公式、表/字段依赖与限制条件，放入图的 `knowledge` 状态供生成和检查使用。指标层对 SQL 的字段裁剪见[指标语义层](knowledge/metric.md)。

## 授权 Schema 供给

模型能看到哪些表和列，不由提示词决定，而由服务端生成的 `AuthorizedSchemaSnapshot` 决定：

1. **Schema 目录同步**：系统通过 `SchemaSyncService` / `SchemaSyncRunner` 把允许开放给 AI 的业务表、字段、表关系同步到元数据表（`ai_data_table`、`ai_data_table_column`、`ai_data_table_relation`），并提供缓存 `SchemaCache`。
2. **权限过滤**：`AuthorizedSchemaProvider` 根据当前用户权限码计算 `DataScope`，过滤出用户有权访问的表和列，剔除敏感或不可授权字段。
3. **渲染给模型**：`SchemaRenderer` 把裁剪后的表结构、字段注释和必要的关联关系提供给生成节点。模型请求快照之外的表名或字段名会在静态守卫阶段直接拒绝。

## SQL 守卫（DruidSqlGuard）

`DruidSqlGuard` 基于 Druid SQL AST（不是正则匹配）对每条候选 SQL 做解析和静态规则检查，主要拒绝规则如下：

- **解析与形态**
  - **代码中的拒绝码（示例）**：`PARSE_FAILED`、`MULTI_STATEMENT`、`COMMENT`、`NO_TABLE`
  - 解析失败、多语句、带注释、无表查询均拒绝
- **非只读与集合运算**
  - **代码中的拒绝码（示例）**：`NOT_SELECT`、`UNION_NOT_SUPPORTED`
  - 只允许单条 `SELECT`；`INSERT/UPDATE/DELETE/DDL` 以及 `UNION` 均拒绝
- **星号与变量**
  - **代码中的拒绝码（示例）**：`SELECT_STAR`、`VARIABLE_NOT_ALLOWED`
  - 禁止 `SELECT *`（含 `t.*`）和使用数据库会话变量
- **危险函数与子句**
  - **代码中的拒绝码（示例）**：`DANGEROUS_FUNCTION`、`DANGEROUS_CLAUSE`
  - 拦截黑名单危险函数及文件写入、显式加锁等危险子句
- **系统库与越权表**
  - **代码中的拒绝码（示例）**：`SYSTEM_SCHEMA`、`TABLE_NOT_ALLOWED`
  - 禁止跨库访问系统库（如 `mysql`、`information_schema` 等）及访问未授权表
- **字段白名单与复杂关联**
  - **代码中的拒绝码（示例）**：`COLUMN_NOT_ALLOWED`、`JOIN_COLUMN_UNRESOLVED`、`JOIN_COMPLEX_NOT_SUPPORTED`
  - 每个字段必须在授权列集合内；复杂多表关联受专门约束
- **逻辑删除强制条件**
  - **代码中的拒绝码（示例）**：`SOFT_DELETE_FILTER_MISSING`
  - 带 `deleted` 字段的逻辑删除表，WHERE 中**必须显式包含 `deleted = 0`**，防止把已删除单据算进统计
- **LIMIT 与全量冲突**
  - **代码中的拒绝码（示例）**：`LIMIT_TOO_LARGE`、`FULL_AND_LIMIT_CONFLICT`
  - `LIMIT` 字面量不得超过 `maxTotalRows`（默认 2000）；声明需要完整全量数据时禁止同时写死小 `LIMIT`
- **游标排序前提**
  - **代码中的拒绝码（示例）**：`ORDER_BY_EXPRESSION_NOT_ALLOWED`、`SORT_KEY_NULLABLE`
  - 单表全量/分页需游标翻页时，排序键必须是已授权的、非空的可排序列，保证翻页稳定不重复

## 只读连接池与执行限制

静态守卫之外还有数据库与连接池层面的独立防线（配置前缀 `erp.ai.sql`）：

- **独立只读数据源**：默认账号 `erp_ai_ro`（环境变量 `ERP_AI_SQL_USERNAME` 覆盖），连接池名 `erp-ai-readonly`，`max-active: 2`、`min-idle: 1`、`max-wait-ms: 3000`——最多 2 个并发查询连接，慢 SQL 不会拖垮 ERP 业务连接池。JDBC URL 强制 `allowMultiQueries=false`。
- **双重只读保护**：Druid Wall 防火墙拦截危险语句形态；同时 `session-read-only: true` 会在会话级开启只读模式兜底，数据库账号本身也应配置为 MySQL 只读权限。
- **执行限额与超时**（`ReadOnlySqlExecutor`、`CursorPager`）：
  - 默认页大小 `page-size: 200` 行（也是判断模型是否该主动声明 LIMIT 的参考阈值）；
  - 单次查询最大总行数 `max-total-rows: 2000`、最多翻页 `max-pages: 10`，**超出上限明确报错而不是静默截断后当成全量**；
  - 单条 SQL 超时 `query-timeout-seconds: 10` 秒，超时通过 `SqlStatementCancellation` 请求取消 JDBC Statement；慢查询观察阈值 `slow-sql-millis: 1000` 记入 Druid 统计。

## 数据集与完整性语义

查询结果写入数据集目录（`erp.ai.dataset.directory`，默认 `./data/ai-datasets`，保留 `ttl-days: 15` 天）并在数据库 `ai_dataset` 表登记元信息，访问时通过 `DatasetAccessVerifier` 校验归属权限。

后续智能体可使用三个工具围绕数据集工作：

- **`query_sql_data`**：发起一次新的只读取数，返回数据集 ID、字段与完整性状态
- **`readDataset`**：按数据集 ID 分页读取已发布的数据行（默认从第 0 行开始）
- **`listDatasets`**：列出当前会话可访问数据集的字段、说明、行数和最多两行预览

**完整性状态解读**：

- 返回的 `completed`（本次查询读取是否完成）**只代表本次查询计划的数据读完了，不自动等于用户业务语义上的全量**。例如用户要“过去一个月所有销售明细”，若超过行数或页数上限未完成全量分页，或状态标记为 `PARTIAL`（部分完成）、`NEED_INFO`（缺少必要过滤条件需补充），智能体必须如实说明范围限制，不能把部分汇总当作完整结论。
- 指标口径与业务数据的分工：指标层告诉 SQL 子图“可用库存 = 账面 − 锁定”，SQL 子图只负责按授权结构查出东仓当前的 `stock_qty` 和 `locked_qty` 数值。数值不会由知识层给出。

## 实现参考

- 子图与服务：`erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/capability/sql/SqlGraph.java`、`SqlGraphService.java`、`config/SqlGraphConfiguration.java`
- 守卫与执行：`DruidSqlGuard.java`、`ReadOnlySqlPool.java`、`ReadOnlySqlExecutor.java`、`CursorPager.java`
- Schema 与数据集：`AuthorizedSchemaProvider.java`、`SchemaSyncService.java`、`DatasetAccessVerifier.java`
