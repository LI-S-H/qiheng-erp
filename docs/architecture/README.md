# 系统架构

[项目首页](../../README.md) / [文档中心](../README.md) / 系统架构

## 模块概述

启衡 ERP 是一个 **Java 21 + Spring Boot 3.5.8 的模块化单体系统**：后端 12 个 Maven 模块在编译期划分清晰的依赖边界，运行时由 `erp-admin` 组装为**单个 Spring Boot 进程**对外提供服务；前端是独立的 Vue 3 应用，通过 HTTP 与 SSE 调用后端。系统不采用微服务拆分，跨模块协作依靠同库事务、Java 接口/适配器、Spring 事件、Redis 分布式锁和 RocketMQ 异步消息。

## 整体架构

```mermaid
flowchart TB
    UI["Vue 3 前端（erp-web）"] -->|"HTTP / SSE"| API["erp-admin 接入与安全层<br/>Sa-Token 登录与接口权限"]

    API --> BIZ["基础与进销存模块<br/>security · system · product<br/>purchase · sales · warehouse · return"]
    API --> DASH["工作台模块 erp-dashboard<br/>指标 · 趋势 · 排行 · 风险"]
    API --> AI["AI 模块 erp-ai<br/>编排 · 知识 · 取数 · 分析 · HITL"]

    BIZ --> DB[("MySQL 8 业务库<br/>单据 · 库存 · 基础资料")]
    BIZ -.-> MQ["RocketMQ<br/>评分延迟与异常消息"]

    DASH --> R[("Redis + Redisson<br/>快照缓存 / 排行 / 锁与检查点")]
    AI --> R

    AI --> SR["公共检索 erp-search"]
    AI --> LLM["外部模型服务<br/>pro / flash"]
    AI --> PY["Python Docker 沙箱"]

    SR --> ES[("Elasticsearch<br/>三层知识检索投影")]
    SR --> OL["Ollama 本地模型<br/>4B 评分 · 向量"]

    classDef ui fill:#eef2ff,stroke:#657ec8,color:#18336b
    classDef biz fill:#e3f4ee,stroke:#31795e,color:#114234
    classDef ai fill:#f3ebff,stroke:#8358c7,color:#3d1d75
    classDef inf fill:#fff4df,stroke:#b17b35,color:#684410
    class UI,API ui
    class BIZ,DASH biz
    class AI,SR ai
    class DB,MQ,R,LLM,PY,ES,OL inf
```

## 子模块与文档导航

- **业务履约与并发架构**
  - **文档入口**：[业务架构](business.md)
  - 单据—作业—流水—余额四层结构、正逆向流程、状态机与跨模块锁/事务
- **后端 Maven 工程**
  - **文档入口**：[后端工程说明](../../erp-server/README.md)
  - 12 个模块的 pom 依赖关系、公共组件、跨模块协作与端口实现
- [系统与权限](../modules/system/README.md)：Sa-Token 拦截器、权限码检查与数据访问边界
- [经营工作台](../modules/dashboard/README.md)：指标口径、权限裁剪、快照趋势与缓存机制
- [AI 智能体](../modules/ai/README.md)：主图编排、三层知识、SQL 子图、沙箱与 HITL

## 请求处理标准路径

传统 HTTP 接口调用遵循统一的分层职责：

```mermaid
flowchart TB
    Req["前端 HTTP 请求"] --> Auth["登录态检查<br/>SaTokenDispatchInterceptor（含 SSE 异步分发保护）"]
    Auth --> Ctrl["Controller<br/>StpUtil.checkPermission · @Valid 参数校验"]
    Ctrl --> Svc["Service<br/>事务边界 · 状态机 · 业务规则"]
    Svc --> Mapper["MyBatis-Plus Mapper → MySQL"]
    Svc --> Lock["并发保护<br/>行锁 FOR UPDATE · 乐观锁 · Redisson"]
    Svc -.->|"事务提交后"| Event["缓存失效 / 排行更新 / MQ 异步消息"]
    Mapper --> Resp["统一响应 Result&lt;T&gt;"]
    Lock --> Resp
```

各层边界：

- **Controller 不写业务逻辑**：负责入口权限码、参数校验（Jakarta Validation）和调用 Service。
- **Service 持有事务边界**：涉及多表更新（如订单状态 + 明细锁定量 + 库存锁定量）在一个 `@Transactional` 方法内完成，异常整体回滚。
- **前端树与展示组装**：层级路径和树结构由前端根据后端返回的扁平数据生成，后端提供稳定父节点 ID 与必要业务字段。

## 前端与后端交互

前端工程位于 `erp-web/`：

- **目录组织**：`src/modules/` 按业务域划分（`system`、`product`、`purchase`、`sales`、`warehouse`、`returns`、`dashboard`、`ai`），公共组件、布局和工具在 `components`、`layouts`、`shared`。
- **本地代理**：Vite 开发服务器把 `/api` 请求转发到 `VITE_PROXY_TARGET`（默认 `http://localhost:8080`，而后端默认端口为 `8081`，本地联调时需显式设置 `VITE_PROXY_TARGET=http://localhost:8081`），代理时去掉 `/api` 前缀。前端端口为 `5173`。
- **流式通信（SSE）**：AI 对话与报告/分析进度使用 SSE 推送。后端 `SaTokenDispatchInterceptor` 针对 Servlet 异步分发（`DispatcherType.ASYNC`）做了专门处理：初次请求已认证的复用认证标记，防止流式分派时重复鉴权失败或未认证分派绕过。

## 存储、缓存与异步机制边界

- **MySQL 业务库**
  - **承担职责**：系统、商品、采购、销售、仓储、退货、AI 元数据与三层知识权威表
  - **必须理解的边界**：表结构未声明数据库外键，关联完整性由应用校验与初始化脚本保障；导入数据必须按顺序
- **MySQL 只读连接（AI 专用）**
  - **承担职责**：仅执行 SQL 子图生成的只读查询（`erp-ai-readonly` 池，默认 max-active=2）
  - **必须理解的边界**：与业务写连接池隔离，慢查询不占用业务连接；账号、会话、Wall 三层只读
- **Redis**
  - **承担职责**：登录会话相关存储、工作台快照/趋势/排行缓存、单号 Redis 序列、AI 图检查点（`RedisSaver`）
  - **必须理解的边界**：缓存与数据库非强一致，依赖失效重试、回算与日终校准；更换 Redis 或恢复备份后需同步单号序列
- **Redisson**
  - **承担职责**：分布式锁（退货来源单、销售操作锁、评分合并与消费锁、工作台任务锁、AI 会话锁）
  - **必须理解的边界**：区分固定租期锁与 watchdog 自动续约锁；来源操作锁要求事务内获取、事务完成后释放
- **RocketMQ**
  - **承担职责**：供应商评分 5 分钟延迟触发（延迟等级 9）、系统异常异步上报与重试
  - **必须理解的边界**：MQ 不可用不会回滚已提交业务；消息重投需消费端幂等，定时任务做最终兜底
- **Elasticsearch**
  - **承担职责**：三层知识的 BM25 与向量检索投影（索引 `ai_metric`、`ai_domain_knowledge`、`ai_process_knowledge`）
  - **必须理解的边界**：MySQL 是权威内容来源，ES 索引滞后或失败通过版本回表校验拦截，定期对账和全量重建切别名
- **Ollama / 外部 LLM / Python 沙箱**
  - **承担职责**：本地知识提取评分与向量、外部主对话与分析模型、Python 容器计算
  - **必须理解的边界**：模型调用有独立超时和降级策略；沙箱不可用时明确报错而不是在 JVM 本地执行代码

## 事务提交后发生什么

业务表数据落库后，下游派生数据按各自机制更新，理解这一层才能正确判断“为什么页面数字晚了几秒才变”：

- **销售/采购审核、退货、取消**
  - **传递机制**：Spring 事务提交后事件 `DashboardTrendInvalidatedEvent` + 缓存失效重试
  - **更新目标**：Redis 趋势日金额 Hash
  - **延迟或失败排查方向**：失效重试是否耗尽上报异常；读取是否触发回填；00:05 日终校准是否执行
- **销售相关出库/退货业务**
  - **传递机制**：事务提交后排行调整事件 + Lua 原子脚本
  - **更新目标**：Redis 商品排行 ZSet 与 Hash
  - **延迟或失败排查方向**：是否处于 `rebuilding` 窗口缓冲中；重建脚本是否回放成功
- **采购首次完全入库**
  - **传递机制**：事务提交后 `afterCommit` → Redis Pending 合并 → RocketMQ 延迟消息
  - **更新目标**：`supplier` / `supplier_product` 评分字段
  - **延迟或失败排查方向**：订单是否首次进入 `INBOUND_DONE`、5 分钟窗口是否到期、消费者批次是否匹配、四项分是否齐全为 `READY`
- **业务与任务异常**（更新目标：工作台系统异常待办）
  - **传递机制**：RocketMQ 异步上报 → 消费者按事件 ID 去重入库 `system_exception`
  - **延迟或失败排查方向**：消息字段是否合法、消费端是否触发重投、用户是否有系统异常查看权限

## 统一身份下的两类消费者

工作台和 AI 智能体都从同一套业务事实取数，但消费方式不同：

- **工作台**面向固定高频视图，维护快照、趋势 Hash 和排行 ZSet/Hash，通过预聚合和缓存降低重复统计开销，并在返回时按用户权限逐块裁剪。
- **AI 智能体**面向开放式临时问题，先通过知识层明确指标口径，再由 SQL 子图按授权 Schema 查询当前业务记录；需要深度计算时交给分析智能体与 Python 沙箱；需要写入时回到采购/销售/退货业务服务，不做绕过业务规则的“AI 专用通道”。

## 部署与配置入口

- [本地开发环境](../deployment/local.md)
- [Linux Docker 部署](../deployment/docker.md)
- [配置与敏感信息](../deployment/configuration.md)
- [空测试库初始化](../database/init/README.md)
