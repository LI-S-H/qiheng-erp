# 后端工程说明

[项目首页](../README.md) / [系统架构](../docs/architecture/README.md) / 后端工程说明

## 工程概述

启衡 ERP 后端是 **Java 21 + Spring Boot 3.5.8** 的 Maven 多模块工程，根工程 [`pom.xml`](pom.xml) 管理 12 个子模块。构建后由 `erp-admin` 打成一个可执行 Spring Boot JAR 部署运行——**模块划分体现在代码组织和依赖边界上，运行时是单体进程，不是微服务**。

本文只说明后端工程整体的模块结构、公共能力与协作方式。各业务模块的功能与技术细节统一维护在 `docs/modules/` 下（见文末与下表链接），本目录不再重复维护业务说明。

## Maven 模块与依赖关系

下表“直接依赖的内部模块”取自各子模块 `pom.xml`（不含父 POM `erp-server` 本身，也不展开传递依赖）：

- **`erp-common`**（直接依赖的内部模块：无）
  - **模块职责**：公共 DTO/结果封装、统一异常与错误码、AOP 分布式锁、单号序列生成、跨模块业务事件与常量
- **`erp-search`**（直接依赖的内部模块：无（独立通用模块））
  - **模块职责**：公共检索模块：Elasticsearch 检索/写入/索引别名、文档切片、向量编码、kNN 检索、RRF 融合、本地 GPU 并发门控
  - **详细业务文档**：[检索与排序](../docs/modules/ai/knowledge/retrieval.md)
- **`erp-system`**（模块职责：部门、用户、角色、权限目录及相互授权关系）
  - 直接依赖的内部模块：`erp-common`
  - 详细业务文档：[系统与权限](../docs/modules/system/README.md)
- **`erp-security`**
  - **模块职责**：Sa-Token 登录认证、会话与用户上下文、`StpInterfaceImpl` 权限/角色提供、异步分发拦截保护
  - **直接依赖的内部模块**：`erp-common`、`erp-system`
  - **详细业务文档**：[系统与权限](../docs/modules/system/README.md)
- **`erp-product`**（直接依赖的内部模块：`erp-common`）
  - **模块职责**：商品分类树、商品资料、参考采购价与数量精度
  - **详细业务文档**：[商品管理](../docs/modules/product/README.md)
- **`erp-warehouse`**
  - **模块职责**：仓库、入出库作业、库存调整、余额与流水、预占与来源操作锁支持、回写端口抽象
  - **直接依赖的内部模块**：`erp-common`、`erp-product`、`erp-security`
  - **详细业务文档**：[仓储管理](../docs/modules/warehouse/README.md)
- **`erp-return`**
  - **模块职责**：统一采购退货与销售退货、可退量校验接口、状态机与逆向执行
  - **直接依赖的内部模块**：`erp-common`、`erp-security`、`erp-warehouse`
  - **详细业务文档**：[退货管理](../docs/modules/returns/README.md)
- **`erp-purchase`**
  - **模块职责**：供应商、供货关系、采购订单、供应商四维评分与延迟合并重算
  - **直接依赖的内部模块**：`erp-common`、`erp-product`、`erp-return`、`erp-system`、`erp-warehouse`
  - **详细业务文档**：[采购管理](../docs/modules/purchase/README.md) · [供应商评分](../docs/modules/purchase/supplier-scoring.md)
- **`erp-sales`**
  - **模块职责**：客户、销售订单、库存预占、销售发货进度与来源回写适配
  - **直接依赖的内部模块**：`erp-common`、`erp-product`、`erp-return`、`erp-system`、`erp-warehouse`
  - **详细业务文档**：[销售管理](../docs/modules/sales/README.md)
- **`erp-dashboard`**
  - **模块职责**：工作台概览聚合、权限裁剪、指标快照、趋势缓存、商品排行、库存风险、供应商表现与系统异常消费
  - **直接依赖的内部模块**：`erp-common`、`erp-product`、`erp-purchase`、`erp-return`、`erp-sales`、`erp-security`、`erp-system`、`erp-warehouse`
  - **详细业务文档**：[经营工作台](../docs/modules/dashboard/README.md)
- **`erp-ai`**
  - **模块职责**：主智能体编排、三层知识、SQL 子图、Python 沙箱与分析、报告图、写工具 HITL、会话/经验/技能与预测
  - **直接依赖的内部模块**：`erp-common`、`erp-purchase`、`erp-return`、`erp-search`、`erp-security`
  - **详细业务文档**：[AI 智能体](../docs/modules/ai/README.md)
- **`erp-admin`**
  - **模块职责**：启动类 `ErpApplication`、全局 `application.yml` 与 profile 配置、跨模块 Bean 装配与端到端集成测试
  - **直接依赖的内部模块**：聚合全部业务模块（`erp-security`、`erp-system`、`erp-product`、`erp-purchase`、`erp-sales`、`erp-return`、`erp-warehouse`、`erp-dashboard`、`erp-ai` 等）

### 依赖方向架构图

```mermaid
flowchart TB
    Common["erp-common（所有模块公共依赖，图中省略连线）"]
    Sys["erp-system"] --> Common
    Sec["erp-security"] --> Sys
    Prod["erp-product"] --> Common
    WH["erp-warehouse"] --> Prod & Sec
    Ret["erp-return"] --> Sec & WH
    Pur["erp-purchase"] --> Prod & Ret & WH
    Sal["erp-sales"] --> Prod & Ret & WH
    Search["erp-search（独立公共检索）"]
    Dash["erp-dashboard"] --> Pur & Sal & WH
    AI["erp-ai"] --> Pur & Ret & Search
    Admin["erp-admin（组装为单个可执行 JAR）"] --> Dash & AI & Sal
```

上图省略了部分指向 `erp-common` 的基础连线以保持清晰。值得注意的模块解耦方向：

- **`erp-ai` 对销售/仓储没有直接 pom 依赖**：AI 的单据写工具（`SalesOrderDraftTool` 等）源码里只声明 `@Tool` 参数契约、方法体不调用业务 Service；销售、退货等确认动作由前端确认页用用户身份调用对应业务接口后回传回执。因此 `erp-ai` 的 `pom.xml` 直接依赖集中在 `erp-common`、`erp-purchase`、`erp-return`、`erp-search`、`erp-security`，编译期不与 `erp-sales` / `erp-warehouse` 耦合。

- **仓储不依赖采购/销售**：`erp-warehouse` 只定义回写端口，采购/销售实现回写适配器并依赖仓储，因此依赖箭头从采购/销售指向仓储，不会形成循环。
- **退货不依赖采购/销售**：`erp-purchase` 和 `erp-sales` 都依赖 `erp-return`（用来实现退货模块定义的原单可退量来源接口 `*ReturnSourceProvider`），`erp-return` 反过来只依赖仓储，保证单方向依赖无环。

## 后端整体调用分层

模块内部包结构基本遵循同一套约定：

- `controller` / `api`：REST 接口入口，`StpUtil.checkPermission` 检查接口权限码，`@Valid` 校验入参，返回统一 `Result`。
- `service` / `service/impl`：业务规则、状态机流转与 `@Transactional` 事务边界所在层。
- `domain`：按聚合划分的 `entity`（数据库实体，MyBatis-Plus 注解）、`dto`（入参）、`vo`（出参）、`enums`（状态枚举）、`constant`（业务常量）以及领域内部支撑类。
- `mapper`：MyBatis-Plus Mapper 接口与 XML SQL（复杂关联使用 MPJLambdaWrapper 或 XML 编写，避免无约束 `SELECT *`）。
- `support` / `port`：跨模块协作适配器、库存锁与来源操作锁、评分计算器等支撑组件。
- 定时任务与消息消费者放在模块的 `job`、`mq` 包中。

## 公共能力（跨模块复用）

- **统一响应与异常**（提供位置：`erp-common`）
  - `Result<T>` 成功/失败包装、`PageResult<T>` 分页包装、`BizException` 与 `ErrorCode` 错误码体系
- **分布式锁切面**
  - **提供位置**：`erp-common`（`DistributedLockAspect`）
  - 注解式 Redisson 分布式锁声明（固定租期等场景），与手动 `SourceOperationLockSupport` 互补
- **单号序列生成**
  - **提供位置**：`erp-common`（`AbstractSequenceGenerator` 及各业务前缀生成器）
  - Redis 自增序列 + 数据库最大编号兜底回查 + 分布式锁初始化保护，支持不同业务单据前缀
- **跨模块事件**
  - **提供位置**：`erp-common`（`event.dashboard` 等包）
  - 例如趋势失效事件、商品排行调整事件、异常上报事件，解耦业务事务与缓存/消息动作
- **权限与登录上下文**
  - **提供位置**：`erp-security`（`StpInterfaceImpl`、`UserContext`、`LoginUserService`）
  - Sa-Token 读取当前用户权限码与角色编码，供 Controller 和下游服务/AI 工具获取可信身份

## 认证与权限机制

- 全局拦截：`erp-security` 的 `SaTokenDispatchInterceptor` 对所有受保护请求执行 `StpUtil.checkLogin()`，并处理 SSE 异步分发时的认证标记复用与非法分派拒绝。
- 接口权限：Controller 显式调用 `StpUtil.checkPermission("purchase:query")` 或 `checkPermissionOr(...)`，权限数据由 `StpInterfaceImpl` 从当前登录用户上下文返回。
- 数据级裁剪：工作台的区块权限、AI SQL 子图的授权表范围由各业务服务按当前用户权限进一步过滤，详见[系统与权限](../docs/modules/system/README.md)。

## 数据访问与跨模块协作

- **ORM 与分页**：MyBatis-Plus 配合 MyBatis-Plus-Join（MPJ）做多表关联查询，分页使用 MyBatis-Plus 分页插件。金额、数量等敏感精度字段使用放大整数存储并配合精度工具转换。
- **乐观锁**：订单、库存和评分表普遍带 `version` 字段，更新冲突抛 `OPERATION_FAILED` 提示刷新重试，防止并发覆盖。
- **跨模块同步协作**：通过 Spring Bean 接口（Service 接口、回写端口 Port、来源 Provider 接口）直接在同一事务内调用，保证订单、作业和库存的强一致。
- **跨模块异步协作**：通过 Spring 应用事件（事务提交后触发）和 RocketMQ 消息传递延迟或解耦任务（供应商评分合并重算、系统异常落库）。

## 缓存和消息机制

- **Redis 缓存**：工作台快照、趋势日金额、商品排行 ZSet/Hash 等；AI 模块的 RedisSaver 图检查点也存于 Redis。
- **Redisson 锁**：覆盖单据操作锁（`SourceOperationLockSupport`）、评分合并与消费锁、工作台快照/排行重建锁和 AI 会话执行锁。
- **RocketMQ Topic**：供应商评分 Topic（标签 `SCHEDULED_FIRE` 触发延迟重算）与系统异常上报 Topic（消费端按事件 ID 幂等去重入库）。各 Topic、消费组与开关以 `application.yml` 和 `application-*.yml` 配置为准。

## 本地构建与启动

环境要求 JDK 21 与 Maven 3.9+。在 `erp-server/` 目录执行：

```bash
# 打包启动模块及所需上游模块（跳过测试）
mvn -pl erp-admin -am package -DskipTests

# 运行后端（默认端口 8081）
java -jar erp-admin/target/erp-admin-1.0.0-SNAPSHOT.jar
```

数据库表初始化脚本、模拟数据包以及环境配置说明：

- [本地开发环境](../docs/deployment/local.md) · [配置与敏感信息](../docs/deployment/configuration.md)
- [空测试库初始化](../docs/database/init/README.md) · [模拟数据](../docs/database/demo-data/README.md)
- [接口契约（OpenAPI）](../docs/api/erp-openapi.yaml)

## 各模块详细文档入口汇总

- 全局架构：[系统架构](../docs/architecture/README.md) · [业务架构](../docs/architecture/business.md)
- 传统业务：[系统与权限](../docs/modules/system/README.md) · [商品管理](../docs/modules/product/README.md) · [采购管理](../docs/modules/purchase/README.md)（含[供应商评分](../docs/modules/purchase/supplier-scoring.md)）· [销售管理](../docs/modules/sales/README.md) · [仓储管理](../docs/modules/warehouse/README.md) · [退货管理](../docs/modules/returns/README.md) · [经营工作台](../docs/modules/dashboard/README.md)（含[工作台缓存与排行](../docs/modules/dashboard/cache.md)）
- AI 智能体：[AI 智能体](../docs/modules/ai/README.md) · [知识增强层](../docs/modules/ai/knowledge/README.md) · [实验评测](../docs/modules/ai/knowledge/evaluation.md)
