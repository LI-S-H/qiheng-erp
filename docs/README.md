# 文档中心

[项目首页](../README.md) / 文档中心

这里是启衡 ERP 全站文档的唯一总目录。项目文档按**“全局架构 → 模块文档（传统业务 / AI 智能体）→ 数据与工程参考”**组织，每个业务模块只有一个主文档入口。

## 一、全局架构与工程总览

- [系统架构](architecture/README.md)：系统分层架构、前后端交互、认证权限、Maven 模块关系、存储/缓存/消息协作与事务后机制
- [业务架构](architecture/business.md)：进销存单证、作业、库存与逆向履约主线、并发控制与跨模块一致性边界
- [模块总览](modules/README.md)：传统业务模块与 AI 智能体两大模块清单及子文档导航
- [后端工程说明](../erp-server/README.md)：12 个 Maven 模块的依赖关系、职责、公共能力与跨模块协作方式

## 二、传统业务模块

- [系统与权限](modules/system/README.md)
- [商品管理](modules/product/README.md)
- [采购管理](modules/purchase/README.md)（深入专题：[供应商评分](modules/purchase/supplier-scoring.md)）
- [销售管理](modules/sales/README.md)
- [仓储管理](modules/warehouse/README.md)
- [退货管理](modules/returns/README.md)
- [经营工作台](modules/dashboard/README.md)（深入专题：[工作台缓存与排行](modules/dashboard/cache.md)）

## 三、AI 智能体模块

AI 模块总入口为 **[AI 智能体](modules/ai/README.md)**（包含整体架构图与各层导航）。

### 3.1 编排、工具与记忆

- [任务编排](modules/ai/orchestration.md)：主智能体 ReAct 循环、模型分工、Hook/Interceptor 链与检查点恢复
- [SQL 查询](modules/ai/query.md)：SQL 子图四节点流转、授权 Schema、Druid AST 守卫与只读执行
- [数据分析与报告](modules/ai/analysis.md)：分析智能体、Python 沙箱隔离、需求预测与报告撰写审阅
- [业务工具与人工确认](modules/ai/operations.md)：单据写工具、权限与流程门禁、HITL 确认与追问链路
- [会话与记忆](modules/ai/session.md)：会话与检查点存储、按轮分页、上下文压缩与经验记忆
- [技能管理](modules/ai/skills.md)：外部技能分组加载、索引注入与按需读取

### 3.2 知识增强层与实验评测

入口：[知识增强层](modules/ai/knowledge/README.md)

- [指标语义层](modules/ai/knowledge/metric.md)
- [领域知识层](modules/ai/knowledge/domain.md)
- [操作流程层](modules/ai/knowledge/process.md)
- [检索与排序](modules/ai/knowledge/retrieval.md)
- [实验评测](modules/ai/knowledge/evaluation.md)

## 四、数据库、接口与工程实践

- **数据库设计**
  - **主要入口**：[数据库资料](database/README.md)
  - **补充链接**：[数据库业务关系](database/relations.md) · [数据库表结构](database/schema/README.md) · [数据库设计全局约定](database/database-design-conventions.md)
- **数据初始化**（主要入口：[空测试库初始化](database/init/README.md)）
  - 补充链接：[模拟数据](database/demo-data/README.md)
- **接口契约**（主要入口：[OpenAPI 3 契约文件](api/erp-openapi.yaml)）
  - 补充链接：[统一退货模块接口与模块边界](api/return-module.md)
- **部署与运行**
  - **主要入口**：[部署与运维](deployment/README.md)
  - **补充链接**：[本地开发环境](deployment/local.md) · [Linux Docker 部署](deployment/docker.md) · [配置与敏感信息](deployment/configuration.md)
- [开发规范](development/README.md)：[后端开发规范](backend-development-guide.md) · [前端开发规范](frontend-development-guide.md) · [启衡 ERP 前端界面风格规范](frontend-style-guide.md) · [项目开发规范](project-rules.md)（补充链接）
- **测试**
  - **主要入口**：[测试资料](testing/README.md)
  - **补充链接**：[四模块接口集成测试](testing/integration/README.md) · [后端测试](testing/backend.md) · [前端测试](testing/frontend.md) · [领域知识 RAG 第二轮验收](testing/domain-rag-v2/README.md)

## 五、运行时知识源目录说明

`docs/knowledge/` 下存放的是**后端运行时和测试直接读取的知识源文件**，属于程序运行资源而非普通说明文章，修改或移动路径会直接影响服务：

- **领域知识原文**：`docs/knowledge/domain/`（Markdown 领域文档，供 `DomainDocumentService.importBatch` 导入知识库）；
- **流程规则种子**：`docs/knowledge/process/`（8 篇流程状态机 + 32 篇操作规则，默认种子路径由 `application-ai.yml` 的 `erp.ai.process-knowledge.seed.directory` 指定，测试加载器也直接读取该目录）。

在说明文档中如需引用状态机细节，可直接链接到上述目录中的对应规则文档。
