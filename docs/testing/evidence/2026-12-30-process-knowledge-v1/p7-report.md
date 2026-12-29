# P7 操作流程知识搜索工具

## 变更

- 新增 `ProcessToolOutcome` 与 `ProcessKnowledgeService.searchForTool(...)`：
  - 支持自然语言问题、流程名称、操作名称与知识 ID（`knowledgeIds` 最多 20 个，`query` ≤ 4000 字符）；显式流程/操作名称跳过改写模型直接进入检索，未给名称时强制 `forceSearch=true` 走 2B 判断改写；
  - 按当前智能体实际可见版本（System 已展示 + 本调用方工具已展示）去重：同版本进入 `rehitIds`，未展示或版本变化返回完整正文；MySQL 复核 ID/类型/版本/启用状态，失效 ID 进入 `invalidIds`；检索或数据库异常返回受控 error；
  - 工具只读：不修改 `processContext` 共享 Map，也不回写会话数据库。
- 新增 `ProcessToolFormatter`：统一 `OK`/`ALREADY_PRESENT`/`NO_HIT`/`ERROR` 状态与方案 12.4 固定文案；完整正文按名称+内容拼接为 `content`，不展示内部 ID/版本/编码/评分；正文受 6000 Token 工具正文预算约束，整条知识不截断，超出部分以 `omittedIds`/`omittedHint` 提示再次按 ID 补读（ID/提示/JSON 包装不计入 6000 正文预算，但整体 JSON 仍受模型可用上下文约束）；无命中/无效 ID 附带 `invalidIds` 提示。
- 新增 `SearchProcessKnowledgeTool`（`search_process_knowledge`）：参数 `query`、可选 `processNames`、`operationNames`、`knowledgeIds`；只接受服务端可信会话上下文与流程运行时；非主智能体运行时拒绝；工具展示后仅更新运行时 `toolShownVersions`（按版本），压缩后 `clearToolShown` 可再次取回；记录 `PROCESS_RETRIEVAL` Trace（trigger=tool、状态、展示/省略/重命中/失效 ID、Token、耗时/警告，不含内部评分给模型）。
- 新增 `ProcessKnowledgeToolConfiguration`：受 `erp.ai.process-knowledge.enabled` 与模型开关控制；`MainAgentConfiguration` 仅向主智能体工具列表注册该工具；分析、SQL 子图与报告智能体不注册、不注入流程知识（单测校验源码无引用）。

## 验证

- 单测：`ProcessKnowledgeToolSearchTest` 3/3（自然语言检索/显式名称/ID 补读/重命中/失效/降级）、`SearchProcessKnowledgeToolTest` 4/4（新增标记可见版本且不改 Map、压缩后可再取回、四状态固定文案、ID 补读、参数校验、非主智能体拒绝、6000 正文预算省略、跨智能体边界）通过。
- P7 全量回归 `mvn -pl erp-search,erp-ai -am test` exit 0：erp-search 64/0/0，erp-ai 1060（28 skipped）/0/0，日志 `p7-full-test.log`。
