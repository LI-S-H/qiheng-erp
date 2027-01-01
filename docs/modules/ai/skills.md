# 技能管理

[项目首页](../../../README.md) / [模块总览](../README.md) / [AI 智能体](README.md) / 技能管理

## 模块概述

业务技能（Skill）是**写给智能体阅读的任务方法论与操作规则**，不是直接执行 SQL 或代码的程序模块。它解决的是“面对某类问题该按什么步骤核对、用什么口径计算、调用哪个工具”的问题。

知识与技能的分工：

- **知识增强层**提供企业指标定义（怎么算）、领域解释（为什么）和操作流程规则（什么条件下能执行）；
- **技能**组织完成一类复杂任务的工作流（先确认什么条件、再取哪些数、用什么公式算、结论怎么表达）；
- **工具**负责真正获取数据库事实、运行 Python 或发起业务写入。

## 目录结构与分组可见性

技能从**外部文件系统目录**读取，不打包进 JAR。目录结构如下：

```text
技能根目录/                     # 默认 ./skills（配置 erp.ai.skills.dir）
├── shared/                     # 可选：主智能体与分析智能体共享（当前仓库未建该目录，代码支持为空）
├── main/<技能名>/              # 主智能体可见
│   └── SKILL.md                # 必需，含 YAML front matter（name、description）
└── analysis/<技能名>/          # 分析智能体可见
    ├── SKILL.md
    └── references/             # 可选的 Markdown 参考资料
        └── *.md
```

- **`shared`**（主智能体：✓；分析智能体：✓）
  - **典型内容**：两者通用的分析规范（若与专属组同名，按注册顺序优先使用 `shared`）
- **`main`**（主智能体：✓；分析智能体：✗）
  - **典型内容**：业务问题拆解、条件确认、任务交办、单据操作指导
- **`analysis`**（主智能体：✗；分析智能体：✓）
  - **典型内容**：具体取数步骤、指标计算公式、Python 分析步骤、结果校验

两个专属组可以有同名技能（例如 `main/replenishment` 和 `analysis/replenishment`），它们面向不同角色互不冲突。`main` 中可见的专属技能不会泄漏给分析智能体。

## 当前内置技能清单

仓库 `erp-server/skills` 下内置 **11 个共享方法论技能（主/分析各一份）+ 3 个主智能体专属单据技能**：

- **`demand`**（主智能体侧定位（`main`）：明确需求预测用途、范围和口径）
  - **分析智能体侧定位（`analysis`）**：调用 `forecastDemand`，解释预测方法、参考区间与回测限制
- **`inventory-health`**
  - **主智能体侧定位（`main`）**：拆分周转、结构、库存风险等问题
  - **分析智能体侧定位（`analysis`）**：库存健康指标计算及数据限制（注意：最近入库天数只是估算参考，不等于真实批次库龄）
- **`inventory-policy`**：主智能体侧定位（`main`）：确定补货策略问题与适用场景；分析智能体侧定位（`analysis`）：安全库存、再订货点等参数计算
- **`replenishment`**：主智能体侧定位（`main`）：识别当前或未来库存缺口并组织分析；分析智能体侧定位（`analysis`）：可用量、滚动余额和补货缺口计算
- **`purchase`**（主智能体侧定位（`main`）：规划已确认缺口后的采购执行）
  - **分析智能体侧定位（`analysis`）**：起订量、包装倍数、货值、预算及到货周期计算
- **`supplier-selection`**：主智能体侧定位（`main`）：明确采购定位及选商标准；分析智能体侧定位（`analysis`）：候选供应商筛选、评分引用与对比分析
- **`transfer`**：主智能体侧定位（`main`）：判断跨仓调拨是否优于采购或清仓；分析智能体侧定位（`analysis`）：调拨量、在途与目标仓缺口计算
- **`clearance`**：主智能体侧定位（`main`）：判断积压库存处置方式与优先级；分析智能体侧定位（`analysis`）：库龄、资金占用与清仓效果测算
- **`promotion`**：主智能体侧定位（`main`）：判断促销适用范围与目标；分析智能体侧定位（`analysis`）：促销供给上限与毛利测算
- **`returns`**：主智能体侧定位（`main`）：识别退货原因与影响范围；分析智能体侧定位（`analysis`）：退货率、损耗与责任归属计算
- **`fulfillment`**：主智能体侧定位（`main`）：识别交付风险与紧急程度；分析智能体侧定位（`analysis`）：待发订单与可发库存匹配
- **`purchase-order`**（分析智能体侧定位（`analysis`）：不挂载）
  - **主智能体侧定位（`main`）**：创建、编辑、提交、取消采购单的操作指导（选哪个工具、状态前提、回执处理）
- **`sales-order`**：主智能体侧定位（`main`）：创建、编辑、提交、取消销售单的操作指导；分析智能体侧定位（`analysis`）：不挂载
- **`return-order`**（分析智能体侧定位（`analysis`）：不挂载）
  - **主智能体侧定位（`main`）**：退货单创建、编辑、提交、取消指导：判断退货方向、核对可退数量与仓库、组织确认与回执

技能里的算法是指导模型如何思考和计算的口径模板，不代表所有指标都由固定 Java 服务预先算好，也不意味着只要技能文件存在就一定会被模型选中调用。

## 加载、索引注入与按需读取

`SkillConfiguration` 装配分组注册表 `GroupSkillRegistry` 和索引拦截器 `SkillIndexInterceptor`：

1. **启动与定时扫描**：注册表按 `shared`、`main`、`analysis` 顺序扫描目录，解析每个子目录 `SKILL.md` 的 front matter。技能 `name` 必须与目录名一致，使用小写字母、数字和连字符（如 `inventory-health`），并包含非空 `description`。
2. **系统提示只放索引**：在每轮模型调用前，`SkillIndexInterceptor` 把当前智能体可见的技能**名称和一句话描述**追加到系统消息中，而不一次性把全部 SKILL.md 正文塞进提示词。
3. **模型按需读取正文**：
   - 主智能体通过 `read_skill` 工具（`ReadSkillTool`）读取匹配到的技能 `SKILL.md` 全文；
   - 参考资料通过 `readSkillFile` 工具读取，服务端严格限制为**该技能目录内的 Markdown 相对路径**（拒绝越界路径和可执行脚本等非白名单文件），并设有单次读取大小上限，防止一次把超大参考文档全部读入上下文。
4. **热刷新**：定时任务 `SkillRefreshJob` 按 `erp.ai.skills.refresh-ms`（默认 `30000` ms，即 30 秒，环境变量 `ERP_AI_SKILLS_REFRESH_MS`）检查文件最后修改时间与大小，变化后重载对应分组。文件存在和重载日志出现只代表加载成功，模型是否在真实任务中选中仍取决于模型判断与描述质量。

## 本地与容器部署路径

- **本地从 `erp-server/` 目录启动**：默认 `./skills` 正好指向仓库的 `erp-server/skills`；若从 IDE 或别的目录启动，需通过环境变量 `ERP_AI_SKILLS_DIR` 指向技能目录绝对/相对路径。
- **Docker 部署**：容器内工作目录为 `/app`，Compose 将宿主机技能目录只读挂载到 `/app/skills`（即 `ERP_AI_SKILLS_DIR=/app/skills`）。首次部署前需先在服务器准备技能文件，且注意 Compose 只透传在环境配置中显式声明的变量——仅在 `.env` 文件里加 `ERP_AI_SKILLS_DIR` 而未在 `compose.app.yaml` 声明时不会生效。

配置项汇总：

- **`erp.ai.skills.dir` / `ERP_AI_SKILLS_DIR`**：默认值：`./skills`；说明：外部技能根目录
- **`erp.ai.skills.refresh-ms` / `ERP_AI_SKILLS_REFRESH_MS`**：默认值：`30000`；说明：目录变更检查间隔（毫秒）

## 实现参考

- 装配与注册表：`erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/capability/skill/config/SkillConfiguration.java`、`GroupSkillRegistry.java`
- 索引与读取工具：`SkillIndexInterceptor.java`、`ReadSkillFileTool.java`（同包 `ReadSkillTool` 由 Spring AI 工具回调提供）
- 定时刷新：`bootstrap/job/SkillRefreshJob.java`
- 内置技能源文件：`erp-server/skills/main/`、`erp-server/skills/analysis/`
