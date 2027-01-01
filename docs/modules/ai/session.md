# 会话与记忆

[项目首页](../../../README.md) / [模块总览](../README.md) / [AI 智能体](README.md) / 会话与记忆

## 模块概述

会话与记忆负责让智能体在多轮对话中“记得住前文、断线能恢复、上下文不撑爆、做过的方法能沉淀”。它由四部分组成：

1. **会话与消息持久化**：MySQL 保存会话、消息与执行轨迹，Redis 图检查点（`RedisSaver`）保存可恢复的 ReAct 运行状态。
2. **会话执行并发控制**：Redisson 会话锁防止同一用户在同一会话中并发发起冲突的运行。
3. **上下文压缩**：长会话超出阈值时自动摘要早期消息，同时保留最近原文。
4. **经验提取与复用**：从已完成任务轨迹中提炼可复用经验，合并发布成跨会话目录，供后续任务按需检索。

## 数据存储分工

- **MySQL**（服务的读者：会话列表与归属校验）
  - **表 / Key**：`ai_conversation`
  - **保存内容**：会话归属用户、标题、最近运行状态 `run_status` 等元数据
- **MySQL**（表 / Key：`ai_message`；服务的读者：前端历史渲染、模型近期上下文）
  - **保存内容**：用户提问、助手回复、工具调用与结果（`TOOL_CALL`/`TOOL_RESULT`、`ORDER_TOOL` 等）、确认产物挂载信息、`request_id`
- **MySQL**（表 / Key：`ai_agent_trace`；服务的读者：问题排查、审计与经验提取素材）
  - **保存内容**：工具轨迹、三层知识检索轨迹（`METRIC_RETRIEVAL`、`DOMAIN_RETRIEVAL`、`PROCESS_RETRIEVAL`）、非法追问参数尝试
- **Redis**（表 / Key：`RedisSaver` 检查点）
  - **保存内容**：`messages`（含 `ToolResponseMessage`）、下一执行节点 `nextNodeId`、三层知识运行时 Map、`omittedKnowledgeRefs`、门禁临时凭证
  - **服务的读者**：图暂停与恢复（HITL、追问、重启续跑）

### 检查点与消息表为什么分开

- `ai_message` 面向**人和前端展示**，包含格式化卡片和中文结果说明；
- 检查点中的 `ToolResponseMessage` 面向**模型协议**，必须与 `assistant.tool_calls` 一一配对。

新消息打断旧草稿、追问参数校验失败时，系统只往检查点写模型需要的协议消息，不污染用户可见的 `ai_message` 历史。

### 消息按轮分页

前端历史加载和后端分页接口都按 `request_id`（一次提问标识）分组：

- 服务端先按 `request_id` 分组取出一批完整轮次，再返回这些轮次下的全部消息，避免“一次提问的提问在上一页、答案或报告卡片被切到下一页”。
- 前端同样按 `request_id` 把消息聚合为轮次渲染，每轮一个助手区块，报告、采购/销售草稿卡片等产物挂在所属轮次下。实时 SSE 推送与历史接口返回按消息唯一标识合并去重，重连后不会重复出现同一轮。

## 图检查点与多轮恢复

- **新用户轮**：从检查点恢复已有知识 Map，重新做三层前置检索与预算准入，并在会话锁内清理旧的未确认草稿后启动图。
- **HITL 恢复（确认单据或提交追问答案）**：用 `RunnableConfig` 定位对应检查点，应用外部回执后从 `nextNodeId` 继续执行。期间如果服务重启，Redis 中的检查点仍在，刷新页面后前端根据 `run_status = WAITING_USER` / `awaitingUser` 重新展示待处理卡片。
- **中断工具兜底**：若检查点停在普通工具节点 `_AGENT_TOOL_` 且最后一条 assistant 消息含未响应的 `tool_calls`，下次启动会先补写中断结果的 `ToolResponseMessage`（并检查是否已写过以免重复追加），保证模型 API 消息序列合法。

## 上下文压缩

长会话会使输入 Token 持续增长，主智能体挂载了上下文压缩 Hook（`erp.ai.context` 配置段），在达到阈值时把较早的对话归纳为结构化交接摘要，同时保留最近消息原文。

### 默认参数（`application-ai.yml`）

- **`context.enabled`**（含义：压缩开关）
  - **默认值**：`true`（`ERP_AI_CONTEXT_ENABLED`）
- **`context.max-tokens-before-summary`**
  - **默认值**：`650,000`（`ERP_AI_CONTEXT_MAX_TOKENS`）
  - 触发摘要的历史 Token 阈值（按百万窗口约六成估算）
- **`context.keep-tokens`**
  - **默认值**：`60,000`（`ERP_AI_CONTEXT_KEEP_TOKENS`）
  - 压缩后保留最近原文的 Token 预算
- **`context.min-keep-messages`**：默认值：`8`；含义：至少保留最近的消息条数
- **`context.keep-first-user-message`**：默认值：`false`；含义：是否强制保留首条用户消息
- **`context.summary-model`**（默认值：`flash`）
  - 摘要专用模型档位（独立装配，读取超时 `480` 秒，不沿用对话模型的超时配置）
- **`context.summary-max-output-tokens`**：默认值：`8000`；含义：摘要输出上限
- **`context.summary-input-max-tokens`**：默认值：`800,000`；含义：送入摘要模型的输入上限
- **`context.source-tool-clip-chars` / `source-message-clip-chars`**（默认值：`1000` / `2000`）
  - 构造摘要输入时对超长工具结果和普通消息的单条截断长度

### 安全边界

- **失败不丢原文**：若摘要调用失败、超时、输出被截断或摘要格式不符合要求，Hook 保留原始消息继续运行，绝不拿残缺摘要替换真实对话。
- **口径仍可能丢失**：压缩是模型归纳，日期、仓库、指标口径或用户未确认的假设仍可能在摘要中被简化。关键计算参数应在当前轮明确确认；跨会话库存数值不能沿用历史值，必须重新查库。
- **知识不被压缩掉**：三层知识保存在独立的检查点运行时 Map 中，不依赖 `messages` 列表存活；模型压缩只处理消息历史，压缩后新一轮仍通过 Interceptor 从运行时 Map 重新渲染知识。

## 经验提取、合并与检索

经验体系把单次任务中验证有效的做法（如某类补货缺口先查哪些表、某指标口径易踩什么坑）沉淀为跨会话参考。相关表为：

- `ai_agent_experience`：经验条目（正文、适用智能体类型等，提取阶段记录来源 `source_task_id`）；
- `ai_agent_experience_summary`：已发布经验的目录摘要（供系统提示注入，帮助模型判断是否需要查经验详情）；
- `ai_agent_experience_task`：经验提取任务记录（防止对同一任务重复提取）。

### 定时任务与合并语义

`AiExperienceJob` 受 `erp.ai.experience.enabled`（默认 `true`）和 `erp.ai.experience.cron`（默认 `0 10 3 * * ?`，即每天凌晨 **03:10**）控制，可通过环境变量 `ERP_AI_EXPERIENCE_CRON` 覆盖：

1. **提取阶段**：使用 `flash` 模型从已完成任务轨迹提炼经验（输入 Token 上限默认 600,000、单条输出上限 4,000，工作线程默认 `2`，瞬时错误退避 1000ms、每次运行最多重试 3 次，单次任务最多接收 10 条经验，单条文本上限 400 字）。提取结果先按任务插入 `ai_agent_experience` 并标记 `source_task_id`。
2. **合并阶段**：按智能体类型合并已发布经验并更新 `ai_agent_experience_summary` 目录摘要（合并输入上限 80,000 Token、分页大小 100、合并输出上限 35,000 Token）。合并更新在事务内锁定并核对当前有效集，**物理删除旧经验后批量插入合并结果**——经验表不使用逻辑删除，合并结果也不保留 `source_task_id`，因此每次合并后经验 ID 会变化。
3. **缓存**：目录/检索结果有短期缓存（`cache-seconds` 默认 60 秒），避免每轮模型调用都查库。

### 使用方式与边界

主智能体通过 `experienceInjection.create("MAIN")` 注入经验目录摘要，并在可见时挂载 `searchExperience` 工具供模型按需检索具体经验（检索返回条数 `search-limit` 默认 10 条）。

经验属于**启发式辅助上下文**，存在时效性：过去有效的库存、报价、单据状态和权限规则现在可能已经改变。模型可以参考经验里的排查步骤，但涉及当前数值和状态仍必须走 SQL 查询或业务服务实时校验。

## 实现参考

- 会话运行与消息恢复：`erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/agent/main/MainAgentService.java`、`AgentRunRecorder.java`
- 配置项：`erp-server/erp-ai/src/main/resources/application-ai.yml`（`erp.ai.context`、`erp.ai.experience`）
- 经验任务与工具：`bootstrap/job/AiExperienceJob.java`、`capability/experience/SearchExperienceTool.java`
- 表结构说明：`docs/database/schema/ai.md`
