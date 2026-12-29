# S01 多轮真实会话与恢复

- 主模型末端为捕获模型（不调用收费主模型），领域检索链路为真实本地 2B、Embedding、ES、MySQL，会话恢复使用真实 RedisSaver。
- Q21：货还在我仓里，只是同意了退给供货商，怎么就分配不了？

| 轮次 | 输入 | 决策 | 实际检索 | 渲染ID | System Tokens | 结果 |
|---|---|---|---|---|---|---|
| 1 | 货还在我仓里，只是同意了退给供货商，怎么就分配不了？ | {"needRetrieval":true,"rewrittenQuery":"货已退回供应商但系统无法自动分配回我仓，请解释该业务场景下库存调拨或收货流程的异常原因及解决方案。","degraded":false,"error":null,"elapsedMillis":8195,"model":"qwen3.5:2b-erp-10k"} | true | [91, 87] | 975 | 已记录 |
| 2 | 那实际退出仓库要看什么？ | {"needRetrieval":true,"rewrittenQuery":"实际退出仓库需要依据哪些条件或流程？","degraded":false,"error":null,"elapsedMillis":398,"model":"qwen3.5:2b-erp-10k"} | true | [25, 111, 29, 87, 91] | 1738 | 已记录 |
| 3 | 改成两句话 | {"needRetrieval":true,"rewrittenQuery":"预占发生后实物未分配，实际退出仓库需依据什么条件？","degraded":false,"error":null,"elapsedMillis":457,"model":"qwen3.5:2b-erp-10k"} | true | [2, 42, 24, 129, 43, 78, 4, 25, 87, 91, 111, 29] | 3119 | 已记录 |
| 4 | 那供应商这边呢？ | {"needRetrieval":true,"rewrittenQuery":"供应商那边涉及哪些业务规则或风险点需要补充说明？","degraded":false,"error":null,"elapsedMillis":442,"model":"qwen3.5:2b-erp-10k"} | true | [86, 47, 33, 71, 119, 79, 73, 83, 96, 75, 103, 38, 48, 25, 129, 42, 24, 29, 43, 2, 78, 4, 87, 91, 111] | 5776 | 已记录 |

- 断言失败：[第 3 轮格式化请求仍执行了检索]
