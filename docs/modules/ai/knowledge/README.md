# 知识增强层

[项目首页](../../../../README.md) / [模块总览](../../README.md) / [AI 智能体](../README.md) / 知识增强层

## 模块概述

大模型本身知道通用的会计或进销存概念，却不知道**这家 ERP 里“可用库存”精确按哪个字段相减、“毛利额”卡片为什么不扣成本、采购单在什么状态下允许取消**。如果让模型凭印象编口径，轻则口径前后不一，重则用账面库存直接承诺发货。

知识增强层把企业业务口径、业务机理和操作规则组织成三层可检索、可授权、可按 Token 预算裁剪的知识库，在每轮对话前自动注入模型 System 消息，并允许模型在对话中途通过工具主动补查。

## 为什么需要三层：分别解决什么问题

- [指标语义层](metric.md)
  - **回答的核心问题**：“这个指标怎么定义、公式是什么、依赖哪些表、有什么取数限制？”
  - **典型例子**：账面库存、锁定库存、可用库存、安全库存、销售额
  - **主要消费方**：主智能体、分析智能体、SQL 子图
- [领域知识层](domain.md)（主要消费方：主智能体、分析智能体）
  - **回答的核心问题**：“为什么会出现这个现象、业务因果关系是什么、有哪些坑？”
  - **典型例子**：“账面 100 件为什么不能承诺 80 件”（预占、多仓不可直接相加）、断货导致销量低估需求
- [操作流程层](process.md)（主要消费方：主智能体（含写工具门禁））
  - **回答的核心问题**：“这个单据状态机怎么走、执行某动作的前置条件和限制是什么？”
  - **典型例子**：采购单审核生成入库作业、未入库已审核单才可取消、退货审核会预占库存

三层**不是固定串行流水线**：一次提问可能同时命中指标和领域知识（例如“为什么接不了单”），也可能完全不触发流程检索（纯分析问题时流程层应尽量少打扰）。各层独立判断、独立检索评分，最后再统一汇入会话运行时状态。

## 子模块

- [指标语义层](metric.md)：指标目录建模、MySQL/ES 同步、原句 BM25 与模型判断并行、按需扩展召回、按角色与权限渲染
- [领域知识层](domain.md)：父子块与语义切片、文档同步与向量复用、四路检索与父块覆盖率升级
- [操作流程层](process.md)：流程短文检索与基础相关性过滤、写工具前置门禁 `ProcessKnowledgeGuard`
- [检索与排序](retrieval.md)：通用检索模块 `erp-search`、归一化 RRF、在线五档模型评分、阈值与去重不递补策略
- [实验评测](evaluation.md)：10 组 80 轮多轮测试集、929 项盲评标注、加权精确率公式、U0 到 U3-final 联合实验和流程层 E4 专项对照

## 整体架构与注入时序

知识层把“检索召回”和“模型最终看到什么”分开：ES 命中只代表候选入围，必须经过融合评分、TopK 截断、同版本去重、MySQL 权威回查和 Token 预算准入后，正文才会进入会话 Map 并渲染给模型。

```mermaid
sequenceDiagram
    participant M as 主图服务
    participant K as 检索服务
    participant E as ES / Ollama
    participant DB as MySQL
    participant A as 预算准入
    participant I as 拦截器

    M->>K: 新轮请求与旧知识 Map
    K->>DB: 复核旧知识状态与版本
    K->>E: 前置判断改写与多路检索
    K->>K: 归一化 RRF 融合候选
    K->>E: 入围候选五档评分
    K->>K: 过阈值、截 TopK、去重
    K->>DB: 回表核对启用与权限
    K-->>M: 返回本轮有效候选
    M->>A: 按 Token 预算准入正文
    A-->>M: 准入结果与省略提示
    M->>I: 携带运行时快照调用模型
    I->>I: 按角色渲染 System 正文
```

## 自动前置增强 vs 智能体主动调用

### 两条知识进入模型的路径

- **自动前置增强**（是否更新会话共享 Map：是）
  - **触发时机**：每个新用户消息进入主图前，由 `MainAgentService` 统一调度三层 `prepareTurn`
  - **结果落点**：预算准入后写入三层运行时 Map，由 Interceptor 渲染到主智能体（或下游投影）的 System 消息
- **主动知识工具**
  - **触发时机**：模型在生成或分析过程中判断已有口径不够，主动调用工具
  - **结果落点**：作为普通工具消息 `ToolResponseMessage` 返回给调用方智能体
  - **是否更新会话共享 Map**：**否**（工具自行按可见 ID/版本去重，不改共享 Map）

> 为什么共享 Map 和工具结果要分开？如果工具临时补查的所有知识都合并进三层共享 Map，一次偏离主题的搜索就会永久占用后续每一轮的 Token 预算。放进普通消息后，工具补查内容只在后续对话历史里可见，并能参与上下文压缩。

### 主动知识工具清单

- **`search_metric_knowledge`**（可用智能体：主智能体、分析智能体）
  - **输入与行为**：输入自然语言问题、指标名或数字 ID（显式 ID 直接回表）。按模块权限过滤，剔除调用方已展示的同版本指标；版本已更新时提示已更新并返回新口径
- **`search_domain_knowledge`**（可用智能体：主智能体、分析智能体）
  - **输入与行为**：输入业务问题搜索新领域块，**只返回当前调用方尚未展示的新块**（服务异常单独标识，不能误当作“无业务规则”）
- **`read_domain_knowledge`**（可用智能体：主智能体、分析智能体）
  - **输入与行为**：按块 ID（包括 System 省略提示里给出的块 ID）补读已检索到但当时因预算未展开正文的块
- **`search_process_knowledge`**（可用智能体：仅主智能体）
  - **输入与行为**：补查流程与操作规则短文，返回完整正文（受工具输出预算 `tool-max-tokens` 6000 限制）。只读操作，写工具执行仍须过服务端门禁

### 工具返回状态的语义区分

知识工具把结果区分为新增正文、已展示（重命中）、无命中和服务不可用等状态（`KnowledgeToolStatus`）：

- 返回“已展示”表示当前会话上下文里已有该版本正文，模型可以直接沿用；
- 返回“服务不可用 / 检索异常”与“没有查到相关知识”是**不同结果**，模型不能把 ES 宕机或模型超时解释成“业务上没有这条规则”；
- 前置增强遇到预算不足时，不会静默丢弃——会在 System 里附带精简的**省略提示**（指标给 ID 和名称、领域给块 ID 和标题），引导模型用上述工具按 ID 补读。

## 不同智能体的注入范围与字段投影

下表严格对应代码中的装配（`MainAgentConfiguration`、`AnalysisAgentService` / `AnalysisTool`、`SqlQueryTool` / `SqlGraphService`）：

- **主智能体** `main_agent`（指标语义层：✓（业务口径视图）；领域知识层：✓；操作流程层：✓；主动知识工具：全部 4 个知识工具）
  - **接入方式**：`MainAgentService` 前置准备共享 Map；三个 `*KnowledgeInterceptor(AGENT_MAIN)` 渲染进 System
- **分析智能体**（领域知识层：✓；操作流程层：✗）
  - **指标语义层**：✓（分析视图：公式与编号依赖表说明）
  - **主动知识工具**：`search_metric_knowledge`、`search_domain_knowledge`、`read_domain_knowledge`（无流程工具）
  - **接入方式**：通过 `AnalysisTool` 把主会话共享 Map 做 `forAgent(AGENT_ANALYSIS)` 投影传给分析任务，分析侧自己的指标/领域拦截器渲染；分析不独立跑前置检索
- **SQL 子图**（领域知识层：✗；操作流程层：✗；主动知识工具：**无**（子图内部不挂知识工具））
  - **指标语义层**：✓（SQL 取数约束视图：公式、依赖表与取数要求）
  - **接入方式**：`SqlQueryTool` 传 `forAgent(AGENT_SQL)` 投影给 SQL 子图，`CommonKnowledgeProvider` 把渲染文本放进图的 `knowledge` 状态供生成/检查节点使用
- **报告撰写 / 审阅**（指标语义层：不直接注入三层运行时；领域知识层：不直接注入；操作流程层：不直接注入；主动知识工具：无）
  - **接入方式**：只读取上游已整理的数据集、分析结果与会话材料，避免绕过取数权限

指标层的三种视图字段差异具体为：

- `AGENT_MAIN`：展开业务定义、单位、业务口径公式、计算要求与依赖名称，但**不展开物理表/列级的取数 SQL 细节**（避免主智能体直接拼表列编造数字）；如果用户或指标名涉及物理引用而主视图未展开，渲染器会追加提示说明。无权限查看公式时明确写出“当前权限不支持展开该指标计算公式”。
- `AGENT_ANALYSIS`：展开公式、编号业务依赖（含来源表列表与获取方式说明）和计算要求。
- `AGENT_SQL`：重点给出公式、单位、计算要求与依赖表获取口径，并附带硬约束提示（如“当前权限不支持展开该指标计算公式时不得猜测列或条件生成完整结果”“部分依赖无法核实时不得生成看似完整的结果”）。

领域知识和操作流程知识的正文不区分主/分析视角——它们对可见接收方展示原文块；流程层本身只允许主智能体使用。

## 多轮知识持久化与跨轮状态

三层运行时对象都存放在图检查点（Redis `RedisSaver`）的 State 中，并随运行元数据传给本轮 Interceptor：

- **指标 `MetricKnowledgeRuntime.STATE_KEY`（`metricContext`）**：已准入指标 ID → 完整 `MetricDefinition`（含版本号）的 Map
- **领域 `DomainKnowledgeRuntime.STATE_KEY`（`domainKnowledge`）**：已准入领域块 ID → 块对象与内容 Hash 的 Map
- **流程 `ProcessKnowledgeRuntime.STATE_KEY`（`processContext`）及 `GUARD_TEMP_STATE_KEY`**：已准入流程规则 ID/版本 Map，以及预算满时门禁临时凭证记录
- **`KnowledgeOmissionState.STATE_KEY`（`omittedKnowledgeRefs`）**：按层、知识 ID 和版本记录已经提示过模型哪些省略项，**同版本不重复刷屏提示**

### 新轮次与恢复轮次的不同处理

- **新用户消息**：先复核检查点中旧知识（`revalidate`），再检索本轮新知识并合并准入。复核服务故障时**不以空结果覆盖旧检查点**——宁可保留状态或提示暂不可用，也不把已有的可靠上下文清空。
- **HITL 确认/追问恢复**：只调用 `revalidateOnly` 复核已有知识的启用状态、权限和版本（因为等待确认期间规则或口径可能被停用、用户权限也可能被回收），**不重新检索新关键词**。若指标版本已更新，返回新版本内容；已停用或越权的条目从可见 Map 移除。

## Token 预算与“宽限”准入

三层各有独立的软预算 `normalTokens`（`max-tokens`）和溢出宽限 `overflowTokens`：

- **指标语义层**（常规正文预算 `max-tokens`：12,000；溢出宽限 `overflow-tokens`：256；硬上限（常规+宽限）：12,256）
  - **主动工具输出预算 `tool-max-tokens`**：—（工具自行组装，按指标条目控制）
- **领域知识层**：常规正文预算 `max-tokens`：17,000；溢出宽限 `overflow-tokens`：2,000；硬上限（常规+宽限）：19,000；主动工具输出预算 `tool-max-tokens`：6,000
- **操作流程层**：常规正文预算 `max-tokens`：10,000；溢出宽限 `overflow-tokens`：2,000；硬上限（常规+宽限）：12,000；主动工具输出预算 `tool-max-tokens`：6,000

Assembler（如 `MetricKnowledgeAssembler`、`DomainKnowledgeAssembler`）按综合分/准入顺序逐条把候选放入 Map，计算累计渲染 Token：

- 候选放入后若累计不超过硬上限（常规+宽限），予以保留——少量宽限用于避免最后一条只差几十个 Token 就放不下的情况；宽限不是每条都额外加一份，而是整层共享的硬顶。
- 放不下的候选加入 `omitted` 列表，生成省略提示供模型按需补查；已存在 Map 中的历史内容也会参与容量计算。
- 指标和流程前置准备整体预算默认 **5000 ms**（`prepare-timeout-ms`），并预留 `1500 ms`（`SCORE_RESERVE_MS`）给评分阶段，检索和提取在剩余时间内抢跑，防止本地模型慢响应拖垮整轮对话。注意 5 秒约束的是单层前置准备，不代表整轮对话或三层串行总和一定小于 5 秒。

## 异常与降级总览（三层通用原则 + 差异）

三层共享本地 GPU/CPU 推理资源，`erp-search` 的 `LocalGpuConcurrency` 控制本地模型并发调用，避免多路并发把本地 4B 模型压垮。各层降级的**方向并不完全相同**，必须分开理解：

- **指标层**：原句 BM25 与指标提取并行——提取失败只损失精确/扩展两路，原句 BM25 仍可独立召回；某一路失败时从 RRF 归一化分母的权重和中剔除失败路径；但模型评分（重排）失败时不注入未经评分的新指标，仅保留已复核的已有指标并给出提示。
- **领域层与流程层**：前置判断/改写模型失败时采取**“偏向检索”的 fail-open 策略**（`needRetrieval=true`，退回用原句查询，标记 `degraded`），宁可多召回候选交给后面的相关性过滤和模型评分控噪，也不因为判断模型抖一下就完全不给知识。后续模型评分失败时则保守地不注入未评分的新候选。

各层的具体降级矩阵分别在 [指标语义层](metric.md#异常与降级矩阵)、[领域知识层](domain.md#异常与降级矩阵)、[操作流程层](process.md#异常与降级) 展开。

## 初始化与运行资源说明

以下步骤用于 **MySQL 8 空测试库和独立 ES 环境**，工作目录为 `erp-server/`。只体验进销存时保留 `ERP_AI_ENABLED=false`，无需启用知识层。已有数据的环境先核对迁移记录，勿重跑空库脚本。

### 1. 准备表、模型和连接

1. 按[空库初始化](../../../database/init/README.md)依次执行 01～04。01 已含指标与流程表。再执行[领域知识建表脚本](../../../plans/domain-rag-v1/schema.sql)创建 `ai_domain_document` 和 `ai_domain_chunk`。03 会清空再写入取数白名单。
2. 按[配置说明](../../../deployment/configuration.md)连接 MySQL、Redis、RocketMQ，配置 `ERP_SEARCH_ES_URL`、`ERP_SEARCH_ES_USERNAME` 和 `ERP_SEARCH_ES_PASSWORD`。ES 需安装版本匹配的 IK 分词器。给当前进程提供 `DEEPSEEK_API_KEY` 或 `OPENAI_COMPAT_API_KEY`，勿将实际密钥写进仓库。若需演示 AI 取数，请通过 `ERP_AI_SQL_URL`、`ERP_AI_SQL_USERNAME`、`ERP_AI_SQL_PASSWORD` 配置同一演示库的只读账号，避免复用业务写账号。
3. 启动 Ollama，执行以下两条命令。4B 模型用于改写和评分，默认上下文 8192。更换向量模型后需要重建领域、流程向量索引。

```bash
ollama pull qwen3:4b-instruct-2507-q4_K_M
ollama pull qwen3-embedding:0.6b
```

### 2. 启动并导入

首次启动前在当前终端设置以下环境变量。PowerShell 示例假设已进入 `erp-server/`，Linux 可用 `export` 设置同名变量并指定种子绝对路径。

```powershell
$env:ERP_AI_ENABLED = "true"
$env:ERP_AI_PROCESS_SEED_ENABLED = "true"
$env:ERP_AI_PROCESS_SEED_DIRECTORY = (Resolve-Path ../docs/knowledge/process).Path
```

按[后端启动步骤](../../../../README.md#3-启动后端)启动一次，检查指标和流程同步。指标启动同步默认开启，别名缺失或索引为空时才重建。流程导入读取 8 篇流程和 32 篇操作规则。确认成功后停止该进程，将 `ERP_AI_PROCESS_SEED_ENABLED` 设回 `false`，再运行下面的领域导入示例。

<details>
<summary>首次导入 30 篇领域文档（Java 21，使用现有 Spring 服务）</summary>

项目没有默认扫描领域目录的启动任务。在 IDE 创建临时 Java 类 `ImportDomain`，使用 `erp-admin` 模块的运行时类路径，工作目录设为 `erp-server/`，显式传入上面的连接参数和 AI 开关。运行时会启动完整应用，并向当前配置的 MySQL 与 ES 写入知识。请先确认目标为独立演示环境。文件名是稳定的导入标识，重复使用同名文件可能更新已有内容。

```java
import com.qiheng.erp.admin.ErpApplication;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainDocumentService;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainDocumentService.DomainDocumentInput;
import org.springframework.boot.SpringApplication;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;

public class ImportDomain {
    /** 从仓库内的领域原文目录读取首批文档，仅用于独立演示环境。 */
    public static void main(String[] args) throws Exception {
        var inputs = new ArrayList<DomainDocumentInput>();
        try (var files = Files.list(Path.of("../docs/knowledge/domain"))) {
            for (var file : files.sorted().toList()) {
                String key = file.getFileName().toString();
                if (!key.matches("[0-9]{2}-[a-z-]+[.]md")) {
                    continue;
                }
                String body = Files.readString(file);
                String title = body.lines().filter(line -> line.startsWith("# "))
                        .findFirst().orElseThrow().substring(2).strip();
                inputs.add(new DomainDocumentInput(key, title, key.substring(3, key.length() - 3), body));
            }
        }
        if (inputs.size() != 30) {
            throw new IllegalStateException("请核对首批 30 篇文档及工作目录");
        }
        try (var app = SpringApplication.run(ErpApplication.class, "--server.port=0")) {
            var service = app.getBean(DomainDocumentService.class);
            var init = service.initializeIndex();
            if (!init.success()) {
                throw new IllegalStateException(init.error());
            }
            var results = service.importBatch(inputs);
            for (var result : results) {
                if (!result.success()) {
                    throw new IllegalStateException(result.sourceKey() + " " + result.error());
                }
            }
            var reports = service.reconcileReadOnly();
            if (reports.size() != inputs.size() || reports.stream().anyMatch(r -> !r.clean())) {
                throw new IllegalStateException("请核查领域文档同步状态与 ES 索引差异");
            }
            System.out.println("领域文档对账通过 " + reports.size());
        }
    }
}
```

按篇导入，每篇独立提交。中途失败时先核对同步失败项，已成功的文档不会整体回滚。看到 `领域文档对账通过 30` 后，关闭示例进程，正常启动后端。

</details>

### 3. 验证首次导入

在 MySQL 核对下列四项，当前首批数据预期依次为 54、40、30 和可检索块数量。领域块数会随语料和切片策略变化。

```sql
SELECT COUNT(*) FROM ai_metric WHERE deleted = 0 AND status = 1;
SELECT COUNT(*) FROM ai_process_knowledge WHERE status = 1 AND sync_status = 'SUCCESS';
SELECT COUNT(*) FROM ai_domain_document WHERE deleted = 0 AND status = 1 AND sync_status = 'SUCCESS';
SELECT COUNT(*) FROM ai_domain_chunk c JOIN ai_domain_document d ON d.id = c.document_id
WHERE c.searchable = 1 AND d.deleted = 0 AND d.status = 1 AND d.sync_status = 'SUCCESS';
```

在 ES 控制台分别执行以下请求。空环境预期指标共 55 条（含停用的库存周转率），流程 40 条，领域数量与最后一条 SQL 相同。若条数不符，先核对别名指向、同步状态和启动日志，再排查模型与分词器。

```http
GET ai_metric/_count
GET ai_process_knowledge/_count
GET ai_domain_knowledge/_count
```

## 实现参考

- 三层能力服务：`erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/capability/knowledge/`（`metric`、`domain`、`process`）
- 智能体接入层：`agent/knowledge/`（`budget` 预算准入、`interceptor` 注入、`renderer` 渲染、`guard` 门禁、`tool` 主动工具、`hook` 状态同步）
- 通用检索：`erp-server/erp-search/`
- 运行时配置：`erp-server/erp-ai/src/main/resources/application-ai.yml`
