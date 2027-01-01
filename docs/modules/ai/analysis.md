# 数据分析与报告

[项目首页](../../../README.md) / [模块总览](../README.md) / [AI 智能体](README.md) / 数据分析与报告

## 模块概述

数据分析模块负责把已取到的数据集变成可验证的计算结论、图表和正式报告。它由三层组成：

1. **分析智能体**（`analyzeData` 工具入口）：独立的数据分析专家 ReAct 智能体，使用 `proChatModel`。
2. **Python 沙箱执行层**：在受控 Docker 容器中运行模型编写的 Python 代码做统计、建模和制表，与 ERP 后端进程隔离。
3. **报告子图**：把多步分析的材料整理、撰写为结构化报告，并由独立审阅角色核查质量。

## 分析智能体

主智能体通过工具 `analyzeData` 把一项明确的分析目标交办给分析智能体，参数包括分析目标说明、已确认的业务范围/条件，以及可选的已有数据集引用（`datasetIds`）。

`AnalysisTool` 从服务端运行上下文取出可信用户身份和进度通道，并把**主会话共享知识**投影后传给分析智能体：

- 指标知识以 `AGENT_ANALYSIS` 视角注入（带计算公式与依赖表说明）；
- 领域知识以 `AGENT_ANALYSIS` 视角注入；
- **流程操作知识不传给分析智能体**（分析不做单据写入，无需操作前置规则）。

分析智能体内部挂载的工具包括：`query_sql_data`、`readDataset`、`listDatasets`、分析结果读取工具、Python 工具（`prepareAnalysisData`、`executePython`）、预测工具 `forecastDemand`、知识补查工具（`search_metric_knowledge`、`search_domain_knowledge`、`read_domain_knowledge`）以及参考资料读取工具。它可以直接补查缺失数据，不要求主智能体预先查好所有表。

分析结果（任务完成状态、文本摘要、CSV/JSON/JSONL 结果文件及引用元信息）保存在 `ai_analysis_result` 表与结果存储目录（`erp.ai.python.result-directory`，默认 `./data/ai-python-results`，保留 `ttl-days: 30` 天）。工具 `listAnalysisResults` 和 `readAnalysisResult` 用于查询和读取这些已保存结果。

## Python 沙箱与隔离设计

LLM 生成的代码具有不确定性，直接在 Spring Boot JVM 进程内执行 Python 会带来依赖冲突、资源耗尽、残留子进程和文件越界等风险。项目将分析计算放到基于 Docker 的独立沙箱中执行：

### 容器运行约束

沙箱配置见 `PythonSandboxRuntime`：

- **沙箱镜像**
  - **值**：`erp-ai-sandbox:local`（`erp.ai.python.sandbox-image`）
  - 预装分析依赖的隔离镜像，需部署时预先构建/拉取
- **安全级别**（作用：非特权容器运行）
  - **值**：`securityLevel("high")`、`privileged: false`
- **内存上限**
  - **值**：`mem_limit: "512m"`
  - 限制单容器内存，防止 OOM 拖垮宿主机
- **CPU 配额**（作用：限制单任务 CPU 占用）
  - **值**：`nano_cpus: 1_000_000_000`（1 核）
- **独立网络（可选但推荐）**
  - **值**：`ERP_AI_SANDBOX_NETWORK` 非空时启用 `IsolatedDockerClientStarter`
  - 强制容器网络模式绑定到指定的隔离 Docker 网络（按网络名校验白名单格式），与业务内网隔离

### 分析容器池与生命周期

- **双池隔离**：分析专用池 `AnalysisSandboxPool` 默认大小 `analysis-pool-size: 2`；预测任务的 `PredictionSandboxPool` 独立管理，**两类容器不复用**，避免预测长任务挤占交互分析或污染分析环境。
- **借用与空闲回收**：借用默认超时 `60` 秒（`BORROW_TIMEOUT`），池满时明确返回繁忙而非无限排队。后台按 5 分钟间隔心跳检查，容器空闲超过 `sandbox-idle-timeout`（默认 `PT1H` 即 1 小时）后回收。
- **输入准备与输出收集**：模型先用 `prepareAnalysisData` 把已通过权限校验的数据集按 CSV 等约定格式准备进沙箱输入目录；再调用 `executePython` 执行代码，用 `print` 输出文本、把交付文件写入 `/tmp/erp-analysis/output/`。
- **执行超时与进程清理**：`executePython` 的 `timeoutSeconds` 默认 60 秒，服务端强制夹在 **[10, 300] 秒**区间；单次标准输出读取有大小限制（协议参数 8000）。代码超时、执行环境失联或**无法确认后代子进程已清理**（`TIMEOUT` / `CLEANUP_UNCONFIRMED` 等终态失败）时，旧容器**不会归还池中复用**，而是直接销毁并异步补建新容器，同时保留已保存到服务端的结果文件不受影响。返回给模型的结果带有 `sandboxRecreated` 标识，说明沙箱是否被重建过（重建后需重新准备输入文件）。
- **数据集访问边界**：`executePython` 只能引用当前任务已通过 `prepareAnalysisData` 登记过的 `datasetIds`，不能直接在代码里任意读宿主机数据库或越权拉取其他会话的数据集。

## 商品需求预测工具（`forecastDemand`）

除了通用 Python 计算，分析智能体还挂载了系统预测工具 `forecastDemand`（`ForecastAnalysisTool`）：

- 单次最多预测 **12** 个预测项（商品 × 仓库 × 算法组合），支持日粒度 **1～90** 天预测。
- 工具本身**不直接调用沙箱也不自行实现算法**，而是调用后端已有预测服务，复用预测任务与计算结果。
- 返回逐项预测值、95% 近似参考区间、回测指标与限制说明；参考区间为空表示不可用，不是 0。
- 工具同步等待上限 `forecast.ai-tool-timeout-seconds` 默认 **300 秒**，而底层任务截止默认 420 秒、HTTP 等待上限 450 秒（`420 ≤ 420 < 450 < nginx 600 < 前端 660`，调整时必须保持这个超时递增顺序，否则会出现任务还在算但前端已断连）。工具超时只结束本次等待，后台任务继续执行；重试按计算指纹复用同一任务。
- 若历史数据末尾缺少已确认的销售出库记录，结果会通过 `note` 字段提示“按零处理、可能低估需求”。权限沿用现有工作台或分析入口权限组合，不单独新建预测权限。

## 报告生成与审阅

主智能体在多步取数、计算和核对完成后，通过工具 `createReport` 触发生成正式报告。报告代码位于 `agent/report/`，由 `ReportService` 驱动独立的状态图 `ReportGraph`。

### 报告工作流节点

生产入口使用带分步决策的报告图：

```mermaid
flowchart TB
    P["prepare · 材料准备<br/>汇总数据集与分析产物"] --> W["write · 撰写<br/>生成结构化报告"]
    P -->|"材料不足 / 失败"| E([结束])
    W --> R["review · 审阅<br/>评分并列出问题清单"]
    R --> D{"审阅是否通过？"}
    D -->|"否：重写（最多 3 次）"| W
    D -->|"是"| E
```

- **角色分工**：`ReportAgents` 分别装配报告撰写者（提示词 `prompts/report-writer.md`）和审阅者（`prompts/report-reviewer.md`），`ReportWriterFormatHook` 与 `ReportWriterOutputConverter` 负责把撰写输出转换为结构化格式，格式不合规会被拦截而不进入审阅。
- **审阅控制**：`ReportReviewValidationHook` 校验审阅结论结构（分数、优点、问题列表 `ReportReviewIssue`），`ReportWorkflowNodes` 限制最多修订次数 `MAX_REVISIONS = 3`、一致性重试 `MAX_CONSISTENCY_RETRIES = 3`，防止 writer 与 reviewer 之间无限循环。`ReferenceUnavailable` 等引用问题会影响路由决策。
- **材料读取**：`ReportMaterialPreparer` 和 `ReportReadTools` 在准备材料阶段使用 `readDataset`、`readAnalysisResult` 读取上游已发布的数据集和分析产物，报告不绕过数据集重新直连业务库。
- **持久化与展示**：报告内容与元数据保存在 `ai_report` 表，前端通过 `AiReportController` 获取报告内容、图表数据及引用来源展示。

### 质量边界

报告生成与审阅能检查结构完整性、引用一致性和明显自相矛盾之处，但**不能保证模型推理绝对正确**。报告中的结论仍取决于输入数据集的完整性（是否被行数上限截断）、统计口径、时间范围是否一致。知识层与审阅模型都不替代业务人员对关键财务/库存数字的复核。

## 实现参考

- 分析智能体：`erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/agent/analysis/AnalysisAgentService.java`、`AnalysisTool.java`、`config/AnalysisAgentConfiguration.java`
- Python 沙箱：`capability/python/PythonAnalysisTool.java`、`AnalysisSandboxPool.java`、`PythonSandboxRuntime.java`、`PredictionSandboxPool.java`
- 预测工具：`business/forecast/tool/ForecastAnalysisTool.java`
- 报告图与服务：`agent/report/graph/ReportGraph.java`、`ReportWorkflowNodes.java`、`ReportService.java`、`config/ReportAgentConfiguration.java`
