# S01 多轮真实会话与恢复

- 主模型末端为捕获模型（不调用收费主模型），领域检索链路为真实本地 2B、Embedding、ES、MySQL，会话恢复使用真实 RedisSaver。
- Q21：货还在我仓里，只是同意了退给供货商，怎么就分配不了？

| 轮次 | 输入 | 决策 | 实际检索 | 渲染ID | System Tokens | 结果 |
|---|---|---|---|---|---|---|
| 1 | 货还在我仓里，只是同意了退给供货商，怎么就分配不了？ | {"needRetrieval":true,"rewrittenQuery":"关于货已退回供应商但 ERP 系统无法自动分配库存的异常处理规则是什么？","degraded":false,"error":null,"elapsedMillis":739,"model":"qwen3.5:2b-erp-10k"} | true | [91, 87] | 975 | 已记录 |
| 2 | 那实际退出仓库要看什么？ | {"needRetrieval":true,"rewrittenQuery":"货还在我仓里只是同意了退给供货商，怎么就分配不了？实际退出仓库需要看哪些条件？","degraded":false,"error":null,"elapsedMillis":804,"model":"qwen3.5:2b-erp-10k"} | true | [29, 27, 87, 91] | 1287 | 已记录 |
| 3 | 改成两句话 | {"needRetrieval":false,"rewrittenQuery":null,"degraded":false,"error":null,"elapsedMillis":0,"model":"qwen3.5:2b-erp-10k"} | false | [29, 27, 87, 91] | 1287 | 已记录 |
| 4 | 那供应商这边呢？ | {"needRetrieval":true,"rewrittenQuery":"请解释供应商退库的具体流程、涉及的业务规则及影响","degraded":false,"error":null,"elapsedMillis":572,"model":"qwen3.5:2b-erp-10k"} | true | [96, 90, 99, 71, 87, 91, 27, 29] | 2030 | 已记录 |

- 断言失败：无
