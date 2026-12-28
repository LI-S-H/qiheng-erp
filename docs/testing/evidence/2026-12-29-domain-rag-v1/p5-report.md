# P5 状态、覆盖率、渲染与预算实现与测试记录

- 新增单层 `Map<Long, DomainKnowledgeBlock>` 会话状态模型、`DomainContextState` JSON 恢复、`DomainKnowledgeRuntime`、`DomainStateHook`、`DomainKnowledgeInterceptor`、`DomainKnowledgeRenderer`、`DomainKnowledgeService`（复核、合并、分组升级、按 ID 补读、降级）、`DomainTurnTrace`。
- 升级规则：仅为本轮新增涉及父块分组，历史子块与新增子块按 ID 去重后原始 token 求和除以父块 token；父块 ≤400 或覆盖率 ≥70% 才尝试升级；零分母/跨文档/父块加载失败保留原历史子块与新增有效子块；升级成功一次性用完整父块替换同组子块。
- 渲染：固定 System 模板原文；整块省略并附补充提示列出 ID；17000/19000 预算及主模型剩余容量交集，提示与通知也计 Token；极小预算只保留短提示或为空，绝不截断正文或溢出。
- 单元测试：
  - `DomainKnowledgeRendererTest` 3/3：16999/17000/18999/19000 整块包含、19001 拒绝并保留补读提示、提示/通知计费、剩余容量交集、极小预算不溢出；
  - `DomainContextStateTest` 3/3：string key/Map 值恢复 long 键单层 Map、顺序保留、工具已展示块不重复进入系统提示；
  - `DomainKnowledgeServiceTest` 4/4：第 8 节完整样例（历史 201/401/402/501，命中 301/401/501 重命中，403/601 通过，202 覆盖率 77.27% 升级替换为 201/202/501/601）；父块加载失败保留 201/401/402/403/501/601；69.9% 不升级、70% 升级、短父块升级、同父多新块、多个父共祖先分别升级；历史无新增提示；过期版本剔除；MySQL 不可用禁用未核实内容且 stateReplace=false 保留 checkpoint；readBlocks 映射升级父、无关/重复/超量拒绝、DB 异常降级；
  - `DomainToolStateWritebackProbeTest` 1/1：工具通过 SAA 原生 `ToolContextHelper.getStateForUpdate` 写入状态并在同轮 checkpoint 持久化；
  - `DomainContextRedisTest`（`ERP_DOMAIN_REDIS_TEST=true`，真实 RedisSaver）2/2：State JSON/Redis 恢复保留 long 键与块字段、System 注入且 USER_INPUT 不污染、工具已展示块隐藏、新 RedisSaver 重启恢复、两个会话并发隔离无串读。
