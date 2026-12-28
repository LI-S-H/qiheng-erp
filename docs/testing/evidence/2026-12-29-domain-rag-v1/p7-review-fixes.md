# P7 独立审核与修复记录

独立审核（只读子代理两路：方案符合性、测试与代码质量）结论：主干 P1–P7 均已实现，未发现越权/跨会话/敏感数据/开发首批数据破坏；提出高/中/低问题后已修复：

- 高：`DomainIndexService.rebuildAll` 切别名后异常不再删除新索引，保留告警与人工处理提示；重建与文档同步加同进程读写锁，避免扫描期间发布的新文档丢投影。
- 高：`HierarchicalChunker` 长表按分隔行定位真实表头，保留说明段/表后正文，不再复制错误表头或丢行；新增“说明段+长表”测试。
- 中：`DomainKnowledgeRenderer` 预算循环先尝试当前整块再决定跨线与停止，避免大量省略标题（提示计费）导致提前停止/反向淘汰；新增多省略块测试。
- 中：`DomainKnowledgeRuntime` 共享块改 volatile 快照，渲染读取一致快照。
- 中：向量模型漂移在同步/重建/会话复核/候选回查显式检测失败，不自动覆盖旧模型；`DomainRerankService` 每次重试前检查总超时，配置校验 `inputBudget+outputReserve+margin <= 2B context`，预算使用 margin。
- 中：本地 2B 与向量 HTTP 调用增加同进程公平信号量限制并发并记录 2B 排队耗时。
- 中：工具 compact 降级保留可补读 ID 且 `omittedIds` 与实际可见一致；工具预算 `availableTokens=0` 正确收敛；搜索工具与 read 工具支持升级映射（含跨轮通过 MySQL parent_id 映射旧子块到会话完整父块）。
- 中：查询改写按完整轮 2→1→0、再逐主题降级并纳入 schema/误差预算；`reconcileAll` 增加全局 ES 孤儿块（错误 documentId）只读检查。
- 低：`MarkdownStructureParser` 修复 ATX 标题后紧跟 `---` 被误判 Setext 的问题；分析子图 DOMAIN_INJECTION 复用当前运行态；已修复/记录的其他低项见审核结论。
- 保留为已知低风险：历史末轮重复提问的精确去重策略、局部锁表长期运行清理、全量句子边界参数外的其他硬编码值。
- 复审结果：修复后相关单元测试、P3 隔离真实 MySQL/ES 同步测试均通过；其余高/中问题均已落实代码与回归测试，无未处理高/中问题。
