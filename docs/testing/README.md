# 测试说明与资料索引

本页集中说明项目的测试分类、运行方式、题集位置和本地测试产物规则，**常用测试说明都直接写在本页，不用来回跳转**。各类测试是否通过以具体代码版本、环境和实际运行记录为准；浏览器测试截图、录屏等属于本地运行产物，不代表其他版本自动通过。

## 一、测试体系分类总览

| 测试类别 | 测什么 | 在哪里运行 / 查看 | 详细说明位置 |
|---|---|---|---|
| 知识检索与注入评测 | 主智能体回答前，指标/领域/流程三层知识注入全不全、噪声多不多 | 隔离环境调用真实 ES / MySQL / 本地 Ollama | 实验结论与复算见 [实验评测](../modules/ai/knowledge/evaluation.md)；本页第二节汇总题集与底稿位置 |
| 前端测试 | TypeScript 构建、接口契约检查、页面冒烟、AI 单据交互与预测页面 | `erp-web/` 目录 | 本页第三节（已合并原前端测试说明） |
| 后端单元与集成测试 | Java 服务、仓储、规则与 Mapper 逻辑 | `erp-server/` 目录执行 `mvn test` | 本页第四节（已合并原后端测试说明） |
| 四模块接口链路测试 | 采购、销售、仓储、退货跨模块真实 HTTP 链路 | 本机隔离后端 + PowerShell 脚本 | 本页第四节（已合并原接口集成测试说明） |

## 二、知识检索与注入评测

知识评测衡量的是**注入到 System 消息里的知识质量**（必需点有没有漏、无关知识多不多），不等于外部主模型最终回答的准确率。

### 1. 现有测试题集与报告位置

- **三层联合与演进实验**：完整测试方案、指标公式（R、加权 P、F1）、各阶段结果与公开复算 CSV 见 [知识层实验评测](../modules/ai/knowledge/evaluation.md)。题集分为三套：
  - **80 轮经营分析集**（10 组 × 8 轮，165 个必需点，公开数据在 `docs/modules/ai/knowledge/data/`）；
  - **40 轮流程专项集**（前 8 组单据操作题，31 个流程必需点，V2 三人盲评标注，只评流程层）；
  - **混合业务集 117 轮干净集**（80 轮经营 + 40 轮操作出题后剔除 3 轮问题题，205 个必需点，复评后标签）。
- **领域知识 RAG 第二轮专项验收**：测试输入与规则保留在 [domain-rag-v2/](domain-rag-v2/README.md) 目录（不合并其 8KB 专项测试规范，避免混淆）：
  - `questions.jsonl`：共 58 题（Q01–Q30 逐篇覆盖、Q31–Q38 跨主题、Q39–Q46 多轮追问与同句异义对、Q47–Q58 无需新增检索），每行仅含 `id`、`query` 和固定 `history`；
  - `reference.jsonl`：事后评分用的预期文档参考，**只用于事后判分，绝不传给在线检索**；
  - 测试要求：每题从空知识快照、独立会话开始，先记录 Git HEAD、两个 JSONL 的 SHA-256、模型标签和检索配置；目录现有文档基线为 30 篇、102 块，不一致时标明差异，禁止直接重导污染。

### 2. 原始实验底稿存档位置（本机仓库外，不入 Git）

以下目录保存了上述知识实验的原始逐轮输出、评审盲评包和复评标签，是本机实验证据库，**请保留不要删除**：

- `E:/Projects/joint-knowledge-final-evaluation/`（约 47MB，80/120 轮联合与前置判断 G6 实验）
  - 官方评分函数：`scoring/score.py`（`score(rows, scope)` 函数）；
  - 前置判断前方案 B 逐轮记录：`runs/20270101-172808/turns.csv`（取 `run = B-current` 的 120 行）；
  - G6 真实运行逐轮记录：`runs/20270101-190801-pre-retrieval-optimization/turns-new.csv`；
  - 64 项争议知识的复评标签：`runs/20270101-190801-pre-retrieval-optimization/dataset/reviewed-labels-v2.csv`。
- `E:/Projects/process-knowledge-experiment-20270101-0205/`（约 23MB，流程专项 E0–E5 实验）：含 `REPORT.md`、`流程知识优化对比.xlsx`、逐轮 `raw/` 记录和离线回放脚本。

## 三、前端测试

在 `erp-web/` 目录执行：

```bash
npm ci
npm run build
npm run smoke:product-categories
```

### 1. 构建与契约静态检查

- `npm run build`：执行 TypeScript 类型检查与生产构建。
- `npm run check:openapi`：检查接口契约与当前数据库结构是否一致；`check:current-schema` 核对初始化 SQL 与表结构说明；退货契约检查核对字段、索引与数量约束。
- 静态检查**不验证模拟数据内容**；模拟数据须按[演示数据说明](../database/demo-data/README.md)单独执行数据校验。修改前端前还须按根目录 `AGENTS.md` 执行 `npm run preflight:frontend -- <scope>` 预检。

### 2. 业务页面冒烟（Playwright）

- 基础冒烟脚本：`smoke:product-categories`（分类页面）、`smoke:system-depts`、`smoke:purchase`、`smoke:sales`、`smoke:warehouse-stocks` 等，完整列表以 `erp-web/package.json` 为准。
- 工作台需求预测脚本直接用 Node 运行：
  - `node scripts/test-dashboard-forecast.cjs`：检查输入校验、契约转换与 API 适配；
  - `node scripts/test-dashboard-forecast-browser.cjs`：用 Playwright + 模拟接口检查区间、图例、回测列表与多种屏幕尺寸，默认访问 `http://127.0.0.1:9072/dashboard`，可用 `DASHBOARD_QA_URL` 覆盖。

### 3. AI 单据确认与人机交互脚本（按场景分组）

- **单据确认、编辑与驳回**：
  - `test:ai-return-hitl`：模拟接口回归，覆盖退货创建、修改、动作、驳回、弹窗居中和层级；
  - `test:ai-return-all-actions`：真实后端 + 真实模型的退货创建、编辑、提交、取消；
  - `test:ai-sales-edit-reject-live`：真实销售单编辑态驳回（校验不写入）；
  - `test:ai-purchase-hitl`：采购单据确认交互。
- **会话与运行状态恢复**：
  - `test:ai-conversation-selection`：会话读取失败回退与未读点；
  - `test:ai-missing-conversation`：运行状态返回会话不存在时清理残留会话并回退；
  - `test:ai-completion-toast`：待回答、采购草稿、销售取消/退货提交取消文案、折叠堆叠、提醒 6 秒收起、点击跳转、`WAITING_USER` 不清待办及刷新后琥珀点恢复。

### 4. 运行环境与 Mock 边界

- 真实链路脚本（如 `*-live`）需要 **8081 后端**和 **5137 前端**同时运行；模拟冒烟脚本可自动启动开发服务器，也可用 `SMOKE_BASE_URL` 指向已有测试服务。
- Playwright 脚本在 Windows 上默认使用 Microsoft Edge，运行机器需具备浏览器与依赖；脚本可能创建截图或修改模拟数据，运行前先确认目标环境与测试数据。
- `VITE_USE_MOCK_AUTH`、`VITE_USE_MOCK_API` 只在开发模式下控制对应模块的模拟模式（并非所有模块都支持同一开关），**模拟验证不能替代真实接口集成测试**。

## 四、后端测试与四模块接口集成测试

### 1. 后端 Maven 测试

在 `erp-server/` 执行：

```bash
mvn test
```

- 具体测试类是否需要 MySQL、Redis、MQ、模型服务或额外配置，应逐项查看测试代码和实际运行结果；**不要因为构建成功就推断所有业务链路已验收**，仅打包或跳过测试更不算测试通过。
- 需要真实服务和数据的检查使用独立测试库、测试账号与隔离基础设施；涉及订单、库存写入的测试会改变目标环境数据，运行前确认隔离，运行后按团队约定处理夹具数据。

### 2. 四模块接口链路测试

- 脚本位置：`erp-server/scripts/run-four-module-api-it.ps1`（详细参数见 `erp-server/scripts/README.md` 及脚本内说明）。
- 覆盖范围：通过真实 HTTP 接口创建测试主数据，覆盖采购入库、销售出库、采购退货、销售退货、库存锁定、幂等、部分执行和并发确认。
- **安全提醒**：运行前准备好已启动的隔离后端、数据库及依赖服务，并通过环境变量提供测试账号。默认只允许本机环回地址，非环回环境需显式启用参数并二次确认。**脚本新增的唯一前缀测试记录不会自动清理，严禁指向生产或真实业务库**；结果和日志不得保留真实个人信息、密码或令牌。

## 五、演示数据与本地测试产物说明

- **演示数据**：数据规则、导入包与验证脚本说明见 [演示数据 README](../database/demo-data/README.md)。
- **本地测试产物目录（均被 Git 忽略，不进仓库）**：
  - `docs/qa-screenshots/`：前端自动化测试默认的截图与录像输出根目录（15 个以上脚本写死了该根路径，**根目录路径不能改名或移动**）。历史运行批次已按月归档在 `docs/qa-screenshots/_archive/YYYY-MM/` 下，新运行产生的批次会照常输出在根目录。
  - `docs/testing/evidence/`：部分历史浏览器测试与 SQL 压测的证据输出目录（代码和测试脚本引用了该路径，保持原位）。
  - 这些截图、日志与结果文件只是**某次本地运行的残留证据**，不能作为其他代码版本通过的凭证。测试账号、记录和截图应使用虚构或脱敏数据，不得包含真实凭据和个人信息。
