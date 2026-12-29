# 第三阶段（操作流程知识层）验收对照表

依据：`docs/plans/process-knowledge-v1/方案.md` 与 `docs/plans/process-knowledge-v1/交接提示词.txt`。

| 阶段 | 方案章节 | 验收项 | 证据/测试 | 状态 |
|---|---|---|---|---|
| P0 | 十七、交接提示词 | 核对现状、建立前两层回归基线 | `p0-baseline-full-test.log`、`baseline-*.txt` | 已完成 |
| P1 | 三、3.2-3.5 | 保留两个 Maven 模块；分离知识业务 Service 与智能体 Runtime/Renderer/Hook/Interceptor/Tool/Guard；Service 不直接操作 ToolContext/OverAllState/ToolResponseMessage/消息列表/Checkpoint | 目录结构与依赖检查、编译与回归、p1-refactor-full-test.log | 已完成 |
| P2 | 四、五、16.1 | 三层预渲染预算准入后再入 Map；最后一条宽限；超硬上限不入 Map；省略记录 `omittedKnowledgeRefs` 懒更新（同版本不重复提示、新版本再提示、可纳入时清理、复核异常不误删）；父块升级失败保留子块；领域补读支持未入正文 Map 的可信提示引用 | 单元测试、真实 Redis 测试、p2-full-test.log | 已完成 |
| P3 | 十二、16.3 | `search_metric_knowledge` 给主/分析；`search_domain_knowledge`/`read_domain_knowledge` 改造；统一状态 OK/ALREADY_PRESENT/NO_HIT/ERROR 与文案；只读不写共享 Map；按当前智能体实际可见正文和版本去重；工具消息压缩后可再取回；主/分析互不污染；流程工具仅主智能体 | 单测、集成测试、压缩后重取测试、p3-full-test.log | 已完成 |
| P4 | 六、八 | `ai_process_knowledge` 单表；独立 ES 索引别名 `ai_process_knowledge`/物理 `ai_process_knowledge_v1`；仅 description 向量化（1024维、batch 8）；增删改/停启用/重试/旧版本竞争/对账/重建与别名切换 | 单测、隔离真实 MySQL+ES 集成测试（p4-report.md、p4-process-sync-it.log） | 已完成 |
| P5 | 九、十 | 复用 2B 模型与第九节提示词；严格 JSON；历史最多2轮/1500 Token 降级；五路召回（双BM25、双向量、名称精确）；权重与 k=60 加权 RRF；无独立模型评分；方向混淆控制 | 改写/检索/业务单测 14 项、p5-full-test.log；真实模型用例与 A-E 对照实验（ProcessKnowledgeEvaluationIT、p10-evaluation.md/json） | 已完成 |
| P6 | 十一、15 | `processContext` State；仅主智能体注入；Renderer 模板；ProcessStateHook/Interceptor；压缩预算计入；ProcessKnowledgeRuntime；Trace PROCESS_RETRIEVAL/PROCESS_INJECTION | 单测 15 项、ProcessKnowledgeRedisIT 真实 Redis 恢复（p6-report.md、p6-redis-it.log）、p6-full-test.log | 已完成 |
| P7 | 十二、8、13 | `search_process_knowledge` 仅主智能体；只读、按可见版本过滤、统一四状态、6000 Token 正文预算、支持按 ID 补读；不维护第二个 Map | 单测 7 项（p7-report.md）、p7-full-test.log；流程未在分析/SQL/报告注册或注入 | 已完成 |
| P8 | 十三、16.4 | 工具绑定 process+operation；权限/人工确认之后写入之前确定性门禁；缺失不执行、补规则进 `processContext` 或预算满时受控临时记录；ToolResponse 包装 `NEED_PREREQUISITE_KNOWLEDGE`；版本变化、MySQL/ES 异常、权限不足、人工拒绝、幂等、确认恢复、采购直写、退货方向、批量调用、有限补漏；普通搜索结果不放行 | 单测 28 项（含真实图调用链）、ProcessGuardIT 隔离真实 MySQL+Redis（p8-report.md、p8-guard-it.log）、p8-full-test.log | 已完成 |
| P9 | 七、十四、交接提示词 4/9 | 按真实 Controller/Service/枚举/校验/测试编写流程与操作文档；校验 Mermaid 可解析；核对业务工具范围；在获准范围初始化数据且不覆盖其他开发数据 | 40 篇文档（docs/knowledge/process/）、Mermaid/状态枚举测试 2 项、隔离种子导入 ProcessKnowledgeSeedIT（p9-report.md、p9-seed-it.log）、p9-full-test.log；受控种子 Runner/加载器、开发主库/主索引初始化待授权未执行 | 已完成（开发库初始化待授权） |
| P10 | 十五、十六、交接提示词 8 | 综合测试、回归、真实环境端到端；对照实验 A-F 与指标统计；独立审核与复审；证据目录与最终报告（实现位置、命令与数据、提交、遗留风险、未验证项、回滚方式） | `p10-report.md`、`p10-evaluation.md/json`、`p10-review.md`、真实 IT 日志、`p10-full-test.log` | 已完成（含独立初审修复与复审） |

## 关键不变量

1. 不新增 `erp-knowledge` Maven 模块，保留 `erp-search`、`erp-ai`。
2. `erp-search` 不引入业务概念、State、System 注入、ERP 权限或指标/流程专属逻辑。
3. 三层权威 Map：`metricContext`、`domainKnowledge`、`processContext`；不维护第二套 Map。
4. 搜索工具只读，不写共享知识 Map。
5. 流程知识/工具仅主智能体；分析、SQL、报告不注入流程知识。
6. 第一版流程检索不使用独立模型评分。
7. 业务流程文档必须依据实际代码，不添加 ERP 不支持的操作。
8. 最终业务正确性仍由后端权限、实时状态、事务、幂等校验保证。
9. 不修改 `docs/plans/process-knowledge-v1/方案.md`。
10. 不自动 push、不使用 `--no-verify`、不覆盖其他工作区改动。
