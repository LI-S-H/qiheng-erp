# P7 固定语料评测（只读开发首批）

- 语料：30 篇、可检索块 102（与只读验收一致）；题集 8 道业务题 + 1 道纯取数题，人工标签仅按文档主题标注。
- 对照：A 原句 BM25；B 原句向量；C 原句双路 RRF；D 四路 RRF；E 加独立 2B 评分综合过滤。

| 题号 | 问题 | E 命中文档 | E 综合Top5 |
|---|---|---|---|
| q1 | 仓库还压着很多货，为什么采购还一直补 | [02-warehouse.md, 30-analysis.md, 06-warehouse.md, 03-warehouse.md, 01-warehouse.md, 07-purchase.md] | [02-warehouse.md, 30-analysis.md, 06-warehouse.md, 02-warehouse.md, 02-warehouse.md] |

- 抽样改写：采购部门为何持续向仓库补货，尽管仓库中积压了大量库存？；检索耗时=4647ms；路由失败=0。

| q2 | 供应商这边呢？ | [10-purchase.md, 01-warehouse.md, 02-warehouse.md, 30-analysis.md] | [10-purchase.md, 01-warehouse.md, 02-warehouse.md, 30-analysis.md, 10-purchase.md] |
| q3 | 给供货商退的货怎么还占库存 | [21-return.md, 06-warehouse.md] | [21-return.md, 06-warehouse.md, 21-return.md] |
| q4 | 采购在途和仓库锁定有什么区别 | [06-warehouse.md, 10-purchase.md, 30-analysis.md, 08-purchase.md, 20-return.md] | [06-warehouse.md, 10-purchase.md, 06-warehouse.md, 06-warehouse.md, 30-analysis.md] |
| q5 | 安全库存为什么频繁提前预警 | [05-warehouse.md, 29-analysis.md, 01-warehouse.md, 10-purchase.md] | [05-warehouse.md, 05-warehouse.md, 05-warehouse.md, 29-analysis.md, 01-warehouse.md] |
| q6 | 供应商绩效评分和产品推荐怎么看 | [16-supplier.md, 19-supplier.md, 18-supplier.md, 11-purchase.md, 26-product.md, 17-supplier.md] | [16-supplier.md, 16-supplier.md, 16-supplier.md, 19-supplier.md, 18-supplier.md] |
| q7 | 销售额突然变化异常排查顺序 | [14-sales.md, 22-return.md, 12-sales.md, 05-warehouse.md] | [14-sales.md, 22-return.md, 14-sales.md, 12-sales.md, 05-warehouse.md] |
| q8 | 采购与仓库协同为什么仓库还有积压 | [30-analysis.md, 02-warehouse.md, 06-warehouse.md, 01-warehouse.md, 03-warehouse.md] | [30-analysis.md, 02-warehouse.md, 02-warehouse.md, 06-warehouse.md, 01-warehouse.md] |
| q9 | 查昨天销售额 | 无需检索 needRetrieval=false degraded=false | - |

## 指标（Top5，按通过/命中块计算）

| 方案 | Recall@5 | StrictPrecision@5 | 明显无关比例 | MRR | 重复率 | 语义规则完整率 |
| E_SCORE | 0.938 | 0.650 | 0.350 | 1.000 | 0.000 | 0.875 |
| A_BM25 | 0.625 | 0.450 | 0.550 | 0.750 | 0.000 | 0.500 |
| B_VECTOR | 0.938 | 0.600 | 0.400 | 1.000 | 0.000 | 0.875 |
| C_RAW_DUAL | 0.875 | 0.625 | 0.375 | 0.938 | 0.000 | 0.750 |
| D_FOUR_RRF | 0.938 | 0.625 | 0.375 | 1.000 | 0.000 | 0.875 |

## 延迟与注入预算

- 检索总耗时（含改写已单独发生在外部、四路+评分）：中位数=4565ms，P95=4681ms；首题冷启动=4681ms（按排序后最大值仅作参考；真实单题耗时见下表记录）。
- 评分耗时中位数=4467ms，P95=4553ms。
- 每次调用 2B 显式 num_ctx=10240、stream=false、think=false；评分输入预算 8500、输出预留 1024、误差 716。
- 注入渲染预算边界（16999/17000/18999/19000/19001、提示计费）已在 P5 `DomainKnowledgeRendererTest` 实测覆盖。
- 显存/GPU 指标未单独采样（本地 Ollama 共享进程），列为未验证项。
