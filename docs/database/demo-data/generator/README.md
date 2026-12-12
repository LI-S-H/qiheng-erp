# 演示数据生成器 v3

本目录用固定随机种子生成一套可用于演示采购、销售、库存、退货和供应商评分的业务数据。生成结果不依赖当前数据库中的旧交易数据，只沿用商品/分类映射与主数据 ID 段。

v3 将销售出库从"客户随机购物篮"改为"商品需求驱动"，使单个 SKU 的时间序列连续可用于预测、补货和安全库存测试；时间窗口改为近 12 个月滚动。

输出中的 `product.reference_purchase_price` 和 `reference_sale_price` 按分写入（`bigint`），与交易金额同一口径；2026-11-22 之前生成的旧包是元口径，不能混用。

## 运行

在 `erp-server` 同级项目根目录执行：

```powershell
cd docs/database/demo-data/generator
python generate_demo_data.py
```

输出到 `out/`：

| 文件 | 说明 |
|---|---|
| `demo-data-v2.sql` | 完整演示数据，导入空库即可 |
| `master-data-v2.sql` | 仅主数据，便于单独检查 |
| `verify-data-v2.sql` | 102 项业务规则检查，第二列为 0 表示通过 |
| `stats-v2.txt` | 数据规模与分布统计 |

## 文件清单

| 文件 | 职责 |
|---|---|
| `generate_demo_data.py` | 生成完整演示数据，输出到 `out/` |
| `shift_demo_dates.py` | 把已有 SQL 的日期和单号整体平移 |
| `render_verify.py` | 按数据截止日渲染检查脚本日期 |
| `verify_data_each.py` | 逐条执行 102 项业务规则 |
| `verify_backend_rules.py` | 23 项后端前置条件 |
| `verify_business_rules.py` | 43 项业务合理性和数据质量边界 |
| `verify_all.py` | 统一检查入口，依次运行三类检查 |
| `export_ai_demo.py` | 从开发库导出 AI 会话、轨迹、数据集、结果、报告、经验和关系 |
| `verify_ai_demo.py` | 校验已导入 AI 快照的数量、文件、业务引用和关系 |
| `refresh-demo-data.ps1` | 生成或平移、可选重建演示库、检查及可选清缓存 |
| `test_generate_demo_data.py` | 生成器纯函数单元测试 |
| `test_refresh_demo_data.py` | 刷新脚本开关和错误处理测试，模拟外部命令，不改真实数据库或缓存 |
| `verify-data-v2.sql` | 102 项检查的 SQL 模板 |
| `categories.tsv`、`products.tsv` | 商品和分类映射输入 |

## 输入

| 文件 | 来源 | 用途 |
|---|---|---|
| `categories.tsv` | 当前库 `product_category` 导出 | 126 个分类（22 个上级、104 个下级），保留原分类层级 |
| `products.tsv` | 当前库 `product` 导出 | 保留 1560 个商品 ID、编码和分类映射 |

商品名称、品牌、规格、参考价、安全库存全部重新生成；供应商、客户、仓库也重新生成，名称按真实业务形态构造，不再使用"演示区域仓 01""华源供应链 001 号"之类的编号名。

## 数据设计

### 主数据

- 仓库 5 个：上海浦东中心仓、广州白云分拨仓、北京顺义北仓、成都双流西仓、武汉江夏南仓，按区域权重分配商品，期末库存量不等。
- 供应商 200 家：按品类专长分组，分优质（20%）、普通（60%）、尾部（20%）三档；尾部供应商交期长、准时率低、次品率高。
- 客户 200 家：连锁超市、便利店、餐饮、电商、社区团购、酒店，信用额度分 5 万至 100 万。
- 商品 1560 个：品牌 × 品名 × 规格组合，规格与品类匹配（如牛奶 250ml×12 盒、大米 5kg/袋），参考价按品类区间分散，毛利率 8%–65%，安全库存按品类分档。
- 包装规格带 `×2装`/`×3装` 的商品按“组”销售：参考价按组放大，月需求和安全库存按组缩小；订单、库存、采购和预测统一使用“组”，规格只描述包装，不参与换算。

### 供货关系

- 约 72% 商品单源，20% 双源，8% 三源；446 个商品有第二供应商。
- 备选供应商分低成本型（价格低 6%–14%、交期长、质量低）和优质型（价格高 4%–14%、交期短）。
- 约 45% 的第二源无采购历史，评分状态保持 `NOT_READY`，用于演示样本不足。
- 报价按分存储，报价有效期部分已过期，起订量分 1–200 件多档。

### 交易

- 时间窗口为近 12 个月滚动：从运行日 12 个月前的当月 1 号到昨天。按月份季节系数生成旺淡季，并按周内形态区分周末型与工作日型品类。
- 采购单约 8500 张：状态覆盖 `DRAFT`、`SUBMITTED`、`APPROVED`、`PARTIAL_INBOUND`、`INBOUND_DONE`、`CANCELLED`；约 58% 为多行明细；约 8%–15% 的已完成单实际到货晚于承诺日，形成交付分梯度。
- 销售单约 43000 张：按商品需求驱动。先给每个 SKU 分配销售档位（A 30%、B 50%、C 20%），再按天判定是否出库、按区域与品类偏好分配给客户，最后同客户同仓同日合并成单。约 91% 为多行明细。
- 价格按普通客户、大客户、促销三档折扣生成，销售单价普遍低于参考售价。
- 退货单约 370 张：采购退货和销售退货各占一半，状态覆盖草稿、待审核、已审核、部分执行、已完成、已取消；已执行的退货生成对应出入库单和库存流水。草稿约占 24%，其余推进到已审核、部分执行、已完成或已取消。
- 未完成单据只保留最近 20 天：销售单草稿/待审核/已审核未出库、采购单草稿/待审核、退货单草稿/待审核/已审核/部分执行，超过 20 天的待确认出入库单自动取消，符合业务人员定期清理未处理单据的习惯。
- 最近 5 天的在途采购单约 30% 生成待确认入库单，避免待确认入库单在期末堆积。

### 销售连续性

- 有销商品 1466/1560，整窗零销 94 个，其中慢销商品占 13%（含零销 6%）。
- 单商品出库天数 P25/P50/P75 为 173/187/314（窗口 12 个月）。
- 相邻出库间隔 P50/P95 为 1/4 天，单商品日均出库约一次，可直接用于日/周级预测与补货测试。
- 慢销与零销商品保留为死库存、冷启动和积压样本。

### 库存

- 期初库存通过每仓一张 `ADJUST_IN` 盘点入库单建账。
- 每天检查再订货点，低于阈值即补货，采购到货时间早于出库时间，库存不出现负数。
- 慢销商品不参与期末清零目标；零库存目标商品在最后阶段清到 0，低库存目标清到安全库存的 60%。
- 约 146 个商品期末零库存、275 个低于安全库存、258 个高于两个月销量；约 494 个商品跨仓存放，并生成成对的调拨出/入库单。
- 期末 `warehouse_stock.locked_qty` 等于未完成销售单锁定量与未执行采购退货锁定量之和。

### 评分

- 先造采购、入库、质检事实，再按系统公式计算：
  - 交付分 `max(0, 10000 × (1 - 罚额 / 应交金额))`，逾期系数 25%/50%/75%/100%。
  - 质量分 `合格金额 / (合格金额 + 不合格金额) × 10000`。
  - 价格分 `min(10000, 参考采购价（分） × 10000 / 报价（分）)`。
  - 推荐分 = 价格分×0.3 + 交付分×0.3 + 质量分×0.3 + 服务分×0.1。
  - 综合分按同一权重汇总供应商级价格分、交付分、质量分、服务分。
- 任一维度缺失时评分状态为 `NOT_READY`，约 43 家供应商保持样本不足。

## 验证方法

1. 建隔离库，依次导入 `docs/database/init/01-schema.sql`、`02-system-demo.sql`、`out/demo-data-v2.sql`。
2. 导入后先重建统计信息，否则 MySQL 8.4 可能因缺少统计信息选择极差计划：

   ```sql
   ANALYZE TABLE sales_order, sales_order_item, purchase_order, purchase_order_item,
     inbound_bill, inbound_bill_item, outbound_bill, outbound_bill_item,
     stock_bill, stock_bill_item, warehouse_stock, product, return_order, return_order_item;
   ```

3. 执行 `python verify_all.py`，依次运行三类检查：
   - `verify_data_each.py`：102 项业务规则；
   - `verify_backend_rules.py`：23 项后端前置条件；
   - `verify_business_rules.py`：43 项业务合理性和数据质量边界。
   任何一项非 0 都会让脚本以非 0 退出。
4. 可选：将后端连接到隔离库，执行真实的提交、审核、入库确认、出库确认流程。

连接参数通过环境变量传入，未设置时默认 `127.0.0.1:3306/erp_demo`：

```powershell
$env:DEMO_DB_HOST='127.0.0.1'
$env:DEMO_DB_PORT='3306'
$env:DEMO_DB_USER='root'
$env:DEMO_DB_PASSWORD='***'
$env:DEMO_DB_NAME='erp_demo_v3'
python verify_all.py
```

检查脚本只读，不会修改数据。

2026-12-05 已在隔离库 `erp_demo_v3` 完成导入，数据截止 2026-12-04，102 项业务规则、23 项后端前置条件和 43 项业务合理性检查全部通过；导入耗时约 26 秒。

## 日期平移与一键刷新

演示数据默认生成到运行日的前一天。日期平移针对生成器输出的 SQL 文件，并非直接平移当前数据库；必须确认输入 SQL 与目标演示数据是同一批次。

刷新脚本在需要重新导入时，只有显式指定 `-RebuildDatabase` 才会删除并重建目标数据库；只有显式指定 `-ClearRedis` 才会清空指定 Redis 容器的第 1 号库。两个开关彼此独立。默认目标是 `erp-mysql-test` 中的 `erp_demo_v3` 和 `erp-redis-test`；不适用于需要保留数据的开发库、已有业务库或共享 Redis。执行前核对数据库、容器、Redis 和输入 SQL，停止相关写入，并完成备份及恢复验证。`-SkipVerify` 会跳过检查，不应作为导入成功的依据。

脚本不内置数据库口令。运行前通过环境变量 `DEMO_DB_PASSWORD` 提供目标演示库用户的口令；请勿把真实口令写入脚本或提交到仓库。

| 脚本 | 作用 |
|---|---|
| `shift_demo_dates.py --days N` | 把 SQL 里的日期和单号整体平移 N 天 |
| `render_verify.py --cutoff yyyy-MM-dd` | 按新的数据截止日重新渲染检查脚本的日期 |
| `verify_data_each.py` | 逐条执行 102 项业务规则检查 |
| `refresh-demo-data.ps1` | 完成平移或生成、按开关重建并导入、检查和按开关清缓存 |

```powershell
# 通过系统凭据窗口输入目标演示库口令；脚本不会读取用户名字段
$credential = Get-Credential
$env:DEMO_DB_PASSWORD = $credential.GetNetworkCredential().Password

# 确认备份后，根据目标库截止日平移本地生成 SQL 并重建目标演示库
.\refresh-demo-data.ps1 -RebuildDatabase

# 重新生成一套数据并重建目标演示库，业务内容会变化
.\refresh-demo-data.ps1 -Mode regenerate -RebuildDatabase

# 如确认 Redis 第 1 号库无需保留，可额外指定 -ClearRedis
# 完成后从当前终端环境清除口令
$env:DEMO_DB_PASSWORD = $null
```

平移只改输入 SQL 中的日期文本和单号日期段；刷新脚本重建库时使用当前 `01-schema.sql`，但不会导入 `03-ai-metadata.sql` 或 `ai-demo/`。若目标演示环境需要 AI 元数据或会话数据，还要按[空库初始化](../../init/README.md)与 [AI 演示数据](../ai-demo/README.md)说明核对并准备。脚本的 Redis 清理不是编号序列同步；重新导入后仍需按[模拟数据包说明](../README.md)在停写期间同步编号序列，再恢复业务写入。

## AI 演示快照重建

业务数据重新生成后，旧会话引用的单号会失效。快照不会自动跟随业务数据变化，`refresh-demo-data.ps1` 也不会重建会话，需要手工执行以下步骤：

1. 用新业务数据启动后端，按 [AI 演示数据](../ai-demo/README.md)的场景重新完成会话。
2. 确认经验任务已处理完：默认每日 03:10 执行；未处理的 `PENDING` 任务不会进入快照。
3. 在仓库根目录执行导出：

   ```powershell
   $env:DEMO_DB_HOST='127.0.0.1'
   $env:DEMO_DB_PORT='13307'
   $env:DEMO_DB_USER='root'
   $env:DEMO_DB_PASSWORD='***'
   $env:DEMO_DB_NAME='erp'
   python docs/database/demo-data/generator/export_ai_demo.py `
     --output docs/database/demo-data/ai-demo `
     --relations-from docs/database/demo-data/ai-demo/ai-demo-data.sql
   ```

4. 导出脚本会校验数据集行数和结果文件大小；重建时加 `--clean-files` 先清空输出目录下的数据集和结果文件，避免残留旧会话文件。本次开发库已同步 29 条关系；如需沿用上一版快照的关系，用 `--relations-from` 指定，导出前先确认来源文件版本。
5. 用空库完整导入一次，确认会话、数据集、结果和关系都能读取，再重新打包。导入后执行：

   ```powershell
   $env:DEMO_DB_PORT='13307'
   $env:DEMO_DB_NAME='erp_pkg_verify'
   python docs/database/demo-data/generator/verify_ai_demo.py
   ```

   脚本会核对数量、文件行数和大小、消息/报告引用的单号与商品、以及关系字段是否存在。

导出不包含 `ai_agent_experience_task` 和 `system_exception`；经验只导出当前有效集。

## 注意

- 金额口径统一按分：商品参考价、交易单价和金额都写 `bigint` 分，数量统一 ×100。
- 固定随机种子为 `20261122`；同一运行日重复生成结果一致。时间窗口锚定运行日，跨天重新生成会得到滚动后的新数据集。
- `verify-data-v2.sql` 中的日期为占位符，生成时按本次窗口注入，不要手工改回固定日期。
- 销售单多行占比约 91%，符合 B2B 客户一次补多个 SKU 的形态；如需演示单行单，应单独构造，不要靠降低出库连续性实现。
- `generate_demo_data.py` 只生成文件，不清理数据库；`refresh-demo-data.ps1` 在需要重新导入时，只有指定 `-RebuildDatabase` 才会删除并重建目标数据库。单独导入 SQL 前必须确认目标为空库或已按需处理，避免主键和单号冲突。
