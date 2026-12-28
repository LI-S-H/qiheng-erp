# P4 领域召回与评分实现与测试记录

- 两套 System 提示词原文分别落地 `prompts/domain/query.md` 与 `prompts/domain/rerank.md`，职责独立；
  快照 SHA-256：query=`94f26f2023e60f9434681843c935a5040393a70631a181a091a290bea83c5458`，
  rerank=`881ee31a61f15266bdfdc8587b84b7d2b45e88350ba283b2e08aa50ad646e822`。
- 新增 `DomainQueryRewriter`/`DomainQueryDecision`、`DomainRerankService`/`DomainRerankResult`、`DomainRetrievalService`/轨迹模型；2B 调用 /api/generate，stream=false、think=false、temperature=0、显式 num_ctx=10240 与 num_predict，System 固定原文，用户输入/历史/正文全部 JSON 数据化。
- 协议降级：改写 true/null、false/字符串、缺字段、额外字段、尾随文字、HTTP 异常、超时和超长输入全部视为异常并按原句双路；forceSearch=true 误判 false 也回退原句；评分严格校验数组顺序/ID 集合/唯一/有限[0,1]，非法 JSON 按配置重试一次，缺分不按满分，部分批失败保留成功批，全失败返回可重试提示。
- 单元测试：
  - `DomainPromptSnapshotTest` 1/1
  - `DomainQueryRewriterTest` 3/3（请求体原文与选项、异常降级、历史/主题/长度预算）
  - `DomainRerankServiceTest` 3/3（数组协议、重试、分批/部分失败、单项超限）
  - `DomainRetrievalServiceTest` 4/4（四路 RRF/去重重命中/阈值、同句仅原句两路、单路故障、全路故障、评分全失败、部分缺分、并列稳定排序）
- 真实本地 IT：`DomainRetrievalModelIT`（`ERP_DOMAIN_REAL_IT=true`，真实 `qwen3.5:2b-erp-10k` + `qwen3-embedding:0.6b` + ES 隔离索引）2/2 通过：
  - 真实模型对“查昨天销售额”返回无需检索；对“查昨天销售额并分析为什么下降”检索并改写；对“给供货商退的货怎么还占库存”保留采购/供应商方向；强制搜索返回 true；追问结合历史改写；
  - 真实模型评分子块 301（采购退货预占）高于 302（客户退货）和 303（无关），且 301≥0.70；
  - 真实端到端检索四路成功，命中并保留 301。
