# 任务编排

[项目首页](../../../README.md) / [模块总览](../README.md) / [AI 智能体](README.md) / 任务编排

## 模块概述

任务编排负责把用户的一轮自然语言请求变成一个可暂停、可恢复、带权限和知识上下文的智能体运行实例。核心载体是 Spring AI Alibaba Graph 的 `ReactAgent`（Bean 名 `main_agent`），外层由 `MainAgentService` 管理服务端的并发锁、前置知识准备、预算准入、检查点恢复和 SSE 事件流。

## 模型分工

项目中模型分为两档外部模型和一组本地模型，各自承担适合的任务：

- **`proChatModel`**（读取超时：300s）
  - **默认模型名（可环境变量覆盖）**：`deepseek-v4-pro`（`OPENAI_COMPAT_MODEL_PRO`）
  - **用途**：**主智能体**与**分析智能体**：需要复杂业务判断、多步规划和报告组织的任务
- **`flashChatModel`**（读取超时：60s）
  - **默认模型名（可环境变量覆盖）**：`deepseek-flash`（`OPENAI_COMPAT_MODEL_FLASH`）
  - **用途**：**SQL 查询子图**生成/检查 SQL、**上下文压缩摘要**、**经验提取与合并**
- **本地知识模型（Ollama）**
  - **默认模型名（可环境变量覆盖）**：`qwen3:4b-instruct-2507-q4_K_M`（`ERP_AI_KNOWLEDGE_MODEL`）
  - **读取超时**：指标 15s / 领域与流程 30s
  - **用途**：三层知识的提取、查询判断改写和五档相关性评分，窗口固定 8192

主智能体在 `MainAgentConfiguration.mainModel` 中显式设置 `parallelToolCalls(false)`：模型每步串行发起工具调用，避免多个写工具或多个依赖前置结果的取数调用在同一批次并发执行造成状态竞争。

## ReAct 运行链装配

### Hook 链

`ReactAgent` 按生命周期阶段执行 Hook（`AFTER_MODEL` 阶段的 Hook 逆序执行，因此配置列表中排在后面的先跑）。主图挂载的 Hook 包括：

- **`MetricStateHook`、`DomainStateHook`、`ProcessStateHook`、`KnowledgeOmissionStateHook`**：在会话状态与运行元数据之间同步三层知识的运行时 Map、省略提示状态和门禁临时凭证，保证跨轮和 HITL 恢复后不丢失
- **`MessageRecordingHook`**：将模型和工具交互按运行轮次记录到持久层
- **上下文压缩 Hook（`erp.ai.context.enabled` 开启时）**：历史 Token 超过阈值时对较早消息生成摘要并保留最近原文（详见[会话与记忆](session.md)）
- **经验目录注入 Hook（`erp.ai.experience.enabled` 开启时）**：注入已发布经验目录摘要，引导模型按需调用经验检索工具
- **`HumanInTheLoopHook`**：对 **13 个工具**配置图级中断审批：采购/销售/退货各自的 4 个写工具（共 12 个）加上 `ask_user` 追问工具
- **`AskUserValidationHook`**：`AFTER_MODEL` 阶段且 `order` 高于 HITL，逆序时**先于 HITL 执行**；预检 `ask_user` 的 `questions` 参数合法性，非法则拦截此次中断并回喂模型修正（连续第 4 次非法直接结束本轮）
- **`OrderToolPermissionHook`**：写工具进入 HITL 前检查当前用户业务权限（如 `sales:create`、`purchase:manage` 等），无权限返回 `forbidden` 结果而不弹确认卡
- **`ProcessKnowledgeGuardHook`**：写工具执行前核验流程规则是否已进入会话且版本有效（详见[操作流程层](knowledge/process.md)）

### Interceptor 链

- **上下文与可信度**：`TrustedToolContextInterceptor` 把服务端可信用户/会话身份放入工具上下文；`ToolRecordingInterceptor` 记录工具轨迹到 `ai_agent_trace`。
- **业务协作上下文**：`AnalysisProgressContextInterceptor`、`ReportProgressContextInterceptor` 向分析与报告工具透传进度通道；`ToolJsonInterceptor` 处理结构化工具结果与事件推送；`BusinessGraphInterceptor` 提供业务图谱辅助信息。
- **三层知识渲染**：`MetricKnowledgeInterceptor(AGENT_MAIN)`、`DomainKnowledgeInterceptor(AGENT_MAIN)`、`ProcessKnowledgeInterceptor(AGENT_MAIN)` 在每轮模型调用前从当前运行时 Map 渲染 System 知识块（按接收方裁剪字段）。
- **技能索引**：`SkillIndexInterceptor` 把可用技能名称与描述追加到系统消息（详见[技能管理](skills.md)）。

主图通过 `.saver(saver)` 绑定 **`RedisSaver`** 持久化图检查点，并设置 `.releaseThread(false)` 以便 HITL 中断后保留线程状态。工具方法本身不执行写库逻辑（业务写工具的 `@Tool` 方法主要声明参数契约，实际写入在确认链路完成）。

## 一轮新消息的完整编排时序

```mermaid
flowchart TB
    Start["获取会话锁并读取检查点"] --> Has{"有未决确认草稿？"}
    Has -->|有| Cancel["作废旧草稿<br/>补写取消工具响应"]
    Has -->|无| Prep["前置准备三层知识<br/>并做 Token 预算准入"]
    Cancel --> Prep
    Prep --> Run["启动 ReactAgent 流式执行"]
    Run --> End{"停在 HITL 节点？"}
    End -->|是| Save["保存检查点与确认卡片<br/>状态 WAITING_USER"]
    End -->|否| Done["保存本轮回复<br/>状态恢复 IDLE"]
```

### 新消息与旧确认冲突的处理

如果上一轮停在单据确认卡片（检查点 `nextNodeId` 以 HITL 节点前缀开头）而用户没有点确认、直接发了新消息，`MainAgentService` 会在会话锁内**主动作废旧草稿**：向检查点消息列表追加对应的取消 `ToolResponseMessage`（保证模型后续看到的 assistant 工具调用都有配对结果），记录取消痕迹，再开始新一轮。这避免了数据库里旧确认仍有效、新对话又生成另一张草稿的双状态并存。

如果检查点停在普通工具节点（`_AGENT_TOOL_`）且存在尚未配对的 `ToolResponseMessage`，服务会先补写中断结果，防止模型 API 因“tool_calls 无响应”而报错。

## 人工确认后的恢复编排

用户在确认页提交决定后，恢复流程与新用户消息有明显区别：

1. 持会话锁读取最新检查点，过期或不匹配抛 `ConfirmationExpiredException`（返回明确业务提示，不覆盖新状态）。
2. 应用确认决定（写入业务回执、门禁补充规则或追问答案），**重新读取最新检查点**，避免用旧快照覆盖刚写入的 State。
3. **只做知识复核（`revalidateOnly`），不重新做前置检索**：新用户消息才会重新提取/判断检索三层知识；恢复确认时只对会话中已有知识重新核对数据库启用状态、版本和当前用户权限，防止确认等待期间口径被停用或权限被撤销，也避免重复检索浪费本地模型耗时。
4. 重新执行三层预算准入，恢复门禁临时凭证，以相同检查点线程继续流式运行，直至完成或再次中断。

## 事件流与 SSE 边界

运行过程中通过 `FluxSink<NodeOutput>` 向前端推送节点事件（文本增量、工具调用、数据集、确认卡片、报告进度等），前端按轮次 `request_id` 聚合渲染。

- 等待用户处置的工具集合（`WAITING_USER_TOOLS`）为 12 个单据工具；追问和单据草稿事件属于不可丢弃的等待事件。
- SSE 客户端主动断开（`AsyncRequestNotUsableException`、broken pipe）只记 DEBUG 日志，不当作系统异常上报；图检查点仍在 Redis，用户刷新后可通过会话状态恢复待确认卡片。
- `/runtime` 查询不存在的会话返回业务错误码 `10002`，不按系统异常处理。
- 会话列表接口回填 `awaitingUser`（最近一轮 `run_status == WAITING_USER` 时为 `true`），刷新页面后可继续提示有待确认事项；该状态只表示最近一轮停在人工处理，不代表未读消息。

## 实现参考

- 装配与 Hook/Interceptor 链：`erp-server/erp-ai/src/main/java/com/qiheng/erp/ai/agent/main/config/MainAgentConfiguration.java`
- 运行生命周期：`agent/main/MainAgentService.java`
- 权限与追问预检：`agent/main/OrderToolPermissionHook.java`、`AskUserValidationHook.java`
