-- 指标目录初始数据：均从项目现有业务口径文档和技能参考整理。
-- 1001 库存周转率（数量法）出库范围尚待业务确认，以 status=0 保存，不参与检索注入。
-- 使用 INSERT IGNORE，重复执行不会覆盖已有维护数据。
INSERT IGNORE INTO `ai_metric`
(`id`, `name`, `aliases`, `keywords`, `description`, `formula`, `dependencies`, `requirements`, `unit`, `module_code`, `status`, `version`, `deleted`)
VALUES
(1001, '库存周转率', JSON_ARRAY('存货周转率', '库存周转次数'),
 JSON_ARRAY('库存消耗速度', '库存流动性', '商品动销', '库存积压', '周转率'),
 '待确认口径：库存健康技能给出的数量法周转率；计划示例使用销售出库数量，但统计期间出库范围（是否仅销售出库、是否扣除销售退货）及平均库存倒推范围需业务负责人确认后发布。',
 '库存周转率 = 期间出库数量 / 平均库存数量',
 JSON_ARRAY(
   JSON_OBJECT('name', '期间出库数量', 'tables', JSON_ARRAY('stock_bill', 'stock_bill_item'), 'acquisition', '业务口径待确认：期间出库流水范围（是否仅 SALES_OUT 或包含其他出库、是否扣除销售退货）确认后，按 stock_bill.bill_type、confirmed_at 和 stock_bill_item.change_qty 汇总并除以100。'),
   JSON_OBJECT('name', '平均库存数量', 'tables', JSON_ARRAY('warehouse_stock', 'stock_bill', 'stock_bill_item'), 'acquisition', '取期初与期末库存数量的平均值；系统没有历史库存快照，期初 = 期末 − 期间入库 + 期间出库倒推；数量统一除以100；流水断档或期初无法倒推时不计算。')
 ),
 JSON_ARRAY('口径待业务确认后发布，不得将待确认定义当作正式口径', '不同单位不能相加，只能按商品或商品加仓库、单位分别计算', '期初库存按倒推公式，流水断档时不计算', '同一报告不能混用成本法和数量法'),
 '次', 'warehouse', 0, 1, 0),

(1002, '可用库存', JSON_ARRAY('可售库存', '库存可用量'),
 JSON_ARRAY('可卖数量', '账面库存', '锁定库存', '可用量'),
 '账面库存减去锁定库存后的可售数量，是判断还能不能接新单的唯一可用口径。',
 '可用库存 = 账面库存 − 锁定库存',
 JSON_ARRAY(
   JSON_OBJECT('name', '账面库存与锁定库存', 'tables', JSON_ARRAY('warehouse_stock'), 'acquisition', '按仓库和商品读取 warehouse_stock.stock_qty 与 locked_qty，均为数量×100 存储；按 (warehouse_id, product_id) 粒度计算 stock_qty − locked_qty，展示前除以100。锁定只是预占，货仍在仓库，可用量可能为负。')
 ),
 JSON_ARRAY('按仓库和商品分别计算，不跨仓库直接合计', '数量按库内值除以100还原', '锁定大于账面时该行可用量为负，停止承诺可用量', '不同单位不能汇总数量'),
 '商品单位', 'warehouse', 1, 1, 0),

(1003, '风险缺口', JSON_ARRAY('安全线缺口', '低库存缺口'),
 JSON_ARRAY('安全库存', '低库存', '缺货风险', '安全线'),
 '当前快照下可用库存低于产品安全库存的差额，回答现在离安全线还差多少。',
 '风险缺口 = max(0, 安全库存 − 可用库存)',
 JSON_ARRAY(
   JSON_OBJECT('name', '可用库存', 'tables', JSON_ARRAY('warehouse_stock'), 'acquisition', '读取 warehouse_stock 的 stock_qty 与 locked_qty，按数量×100口径计算 stock_qty − locked_qty；按仓库和商品行分别计算。'),
   JSON_OBJECT('name', '安全库存', 'tables', JSON_ARRAY('product'), 'acquisition', '读取 product.safety_stock_qty（数量×100），它是产品级阈值，不区分仓库；产品需启用且未删除。')
 ),
 JSON_ARRAY('只用当前库存快照，不含需求预测和在途', '安全库存是产品级阈值，与单个仓库行的可用库存比较', '结果小于0时取0', '风险缺口不是净缺口，也不是建议补货量，三者不能混用'),
 '商品单位', 'warehouse', 1, 1, 0),

(1004, '建议补货量', JSON_ARRAY('补货建议量', '工作台补货量'),
 JSON_ARRAY('补货', '安全库存', '补货建议', '目标库存'),
 '工作台用于补货动作的简化建议量，以两倍安全库存作为目标水位；不是风险缺口，也不是按预测和在途计算的净缺口。',
 '建议补货量 = max(0, 安全库存 × 2 − 可用库存)',
 JSON_ARRAY(
   JSON_OBJECT('name', '可用库存', 'tables', JSON_ARRAY('warehouse_stock'), 'acquisition', '按仓库和商品读取 warehouse_stock.stock_qty − locked_qty，数量按库内值除以100还原。'),
   JSON_OBJECT('name', '安全库存', 'tables', JSON_ARRAY('product'), 'acquisition', '读取 product.safety_stock_qty（数量×100），产品级阈值，不区分仓库；产品需启用且未删除。')
 ),
 JSON_ARRAY('安全库存是产品级阈值，与单个仓库行可用库存比较', '只作补货动作建议，不替代净缺口', '结果小于0时取0', '与风险缺口、净缺口分开命名，不能混用'),
 '商品单位', 'warehouse', 1, 1, 0),

(1005, '库存金额', JSON_ARRAY('库存资金占用', '库存价值'),
 JSON_ARRAY('资金占用', '库存积压', '库存成本', '参考采购价'),
 '按当前库存余额和商品参考采购价估算的库存资金占用金额；属于参考价口径，不是实际库存成本。',
 '库存金额 = Σ（业务库存数量 × 业务参考采购价）',
 JSON_ARRAY(
   JSON_OBJECT('name', '库存数量与参考采购价', 'tables', JSON_ARRAY('warehouse_stock', 'product'), 'acquisition', 'warehouse_stock.stock_qty 与 product.reference_purchase_price 分别按数量×100和分存储，按 product_id 关联；stock_qty × reference_purchase_price ÷ 10000 得到元金额。参考采购价为空的商品金额标为未知，不按0计算。')
 ),
 JSON_ARRAY('参考采购价是估算口径，不是实际成本，不得称为库存成本', '使用数据库原始数量与原始价格计算时，乘积除以10000换算为元；已换算为业务数量和元单价后相乘，不再重复除以10000', '参考价为空时标未知，不按0计', '按仓库和商品粒度，可按仓库或品类汇总；跨单位数量不汇总', '没有销货成本时用参考价估算并注明口径'),
 '元', 'warehouse', 1, 1, 0),

(1006, '滞销', JSON_ARRAY('呆滞', '滞销库存', '慢销'),
 JSON_ARRAY('滞销', '呆滞', '库存积压', '动销慢', '卖得慢'),
 '指定窗口内该仓库该商品没有销售出库且仍有账面库存的滞销状态；默认窗口90天，可由用户指定。',
 '滞销判定 = 近 W 天销售出库量为 0 且当前账面库存 > 0（默认 W = 90 天）',
 JSON_ARRAY(
   JSON_OBJECT('name', '销售出库量', 'tables', JSON_ARRAY('stock_bill', 'stock_bill_item'), 'acquisition', '只统计 stock_bill.bill_type = SALES_OUT 的库存流水，按 stock_bill.confirmed_at 归期；stock_bill_item.change_qty 为负，取反并除以100得到业务数量；采购退货、销售退货入库、库存调整不算市场需求。'),
   JSON_OBJECT('name', '当前账面库存', 'tables', JSON_ARRAY('warehouse_stock', 'warehouse', 'product'), 'acquisition', '读取 warehouse_stock.stock_qty > 0 的仓品余额；warehouse.status=1 且 warehouse.deleted=0，product.status=1 且 product.deleted=0；锁定不影响滞销判定。')
 ),
 JSON_ARRAY('默认窗口90天，用户指定时以用户为准并写明窗口', '只统计已确认销售出库，按出库确认日期归期', '账面库存大于0才可能是滞销，锁定不影响判定', '仓库和商品必须启用且未删除，系统没有滞销标记字段，查询时派生'),
 '状态', 'warehouse', 1, 1, 0),

(1007, '库存周转天数', JSON_ARRAY('周转天数', '销售周转天数'),
 JSON_ARRAY('周转慢', '卖得慢', '库存积压', '动销', '库存周转'),
 '按当前卖货速度估算仓库库存还要多少天卖完的运营近似指标；不是财务口径，也不等同于平均库存周转率。',
 '库存周转天数 = 当前账面库存 ÷（近90天销售出库量 ÷ 90）',
 JSON_ARRAY(
   JSON_OBJECT('name', '当前账面库存', 'tables', JSON_ARRAY('warehouse_stock'), 'acquisition', '按仓库和商品读取 warehouse_stock.stock_qty（数量×100），分子用账面库存而不是可用库存，展示前除以100。'),
   JSON_OBJECT('name', '近90天销售出库量', 'tables', JSON_ARRAY('stock_bill', 'stock_bill_item'), 'acquisition', '只统计 bill_type = SALES_OUT 的库存流水，按 confirmed_at 取近90天，明细 change_qty 为负取反并除以100得到业务数量；采购退货和库存调整不算销售需求。')
 ),
 JSON_ARRAY('近90天销售出库量等于0时返回空并标注无近期销售，不返回0或无穷大', '分子是当前账面库存不是可用库存，不扣锁定', '只用数量不用金额，系统没有历史库存快照', '这是运营近似口径，输出时注明按周转天数口径，不与财务平均库存周转率混报'),
 '天', 'warehouse', 1, 1, 0),

(1008, '销售额', JSON_ARRAY('销售金额', '销售收入', '销售总额'),
 JSON_ARRAY('销售收入', '卖货金额', '经营金额', '订单金额', '销售业绩'),
 '按审核时间归属期内已审核有效销售订单的金额合计，是经营口径销售额。',
 '销售额 = 有效销售订单金额之和',
 JSON_ARRAY(
   JSON_OBJECT('name', '有效销售订单金额', 'tables', JSON_ARRAY('sales_order'), 'acquisition', '筛选 deleted=0 且 status 为 APPROVED、PARTIAL_OUTBOUND、OUTBOUND_DONE 的销售订单，按 approved_at 落在统计期间归期；汇总 total_amount（单位分），展示前除以100得元；草稿、待审核、已取消不计。')
 ),
 JSON_ARRAY('按审核日归期，不使用创建日、提交日或出库日', '只统计 APPROVED、PARTIAL_OUTBOUND、OUTBOUND_DONE 三种状态', '排除逻辑删除记录', '订单金额单位分，展示前除以100'),
 '元', 'sales', 1, 1, 0),

(1009, '销量', JSON_ARRAY('销售出库量', '实际销量', '销售数量'),
 JSON_ARRAY('卖了多少', '销量', '出库量', '销售出库', '动销'),
 '按出库确认时间和实际出库数量统计的销售出库量；与销售订单量不同。',
 '销量 = 已确认销售出库的实际数量之和（按业务数量单位分组）',
 JSON_ARRAY(
   JSON_OBJECT('name', '已确认销售出库数量', 'tables', JSON_ARRAY('outbound_bill', 'outbound_bill_item'), 'acquisition', '筛选 outbound_bill 中 outbound_type=SALES_OUT、status=CONFIRMED、deleted=0 且 confirmed_at 落在统计期间的记录；关联 outbound_bill_item 汇总 current_qty（数量×100），展示前除以100；只算实际确认出库，不把销售订单量当销量。')
 ),
 JSON_ARRAY('按出库确认日期归期', '只统计 CONFIRMED 的 SALES_OUT 出库单', '不同单位分别统计，不能跨单位汇总数量', '销量不是销售订单量，两者不能混用'),
 '商品单位', 'sales', 1, 1, 0),

(1010, '待出库量', JSON_ARRAY('待发量', '未出库数量', '剩余待出数量'),
 JSON_ARRAY('待发', '未发货', '待出库', '交付缺口', '发货'),
 '已提交或审核后尚未实际出库的销售订单剩余数量，按订单数量减去已出库数量计算。',
 '待出库量 = 订单数量 − 已出库数量',
 JSON_ARRAY(
   JSON_OBJECT('name', '销售订单与明细', 'tables', JSON_ARRAY('sales_order', 'sales_order_item'), 'acquisition', '按 sales_order_item.sales_order_id = sales_order.id 关联；筛选 sales_order.deleted=0 且 status 为 SUBMITTED、APPROVED、PARTIAL_OUTBOUND；按明细计算 quantity − outbound_qty（均×100），展示前除以100；草稿和已取消不计；明细表没有 deleted 列。')
 ),
 JSON_ARRAY('只统计 SUBMITTED、APPROVED、PARTIAL_OUTBOUND 三种状态', '草稿不占用库存、已取消不发货，都不计入', '按仓库和商品汇总，不能用全公司总量代替', '数量按库内值除以100还原，按业务数量统计，不按金额'),
 '商品单位', 'sales', 1, 1, 0),

(1011, '采购成交额', JSON_ARRAY('采购金额', '采购总额', '采购额'),
 JSON_ARRAY('采购花了多少钱', '采购金额', '采购订单金额', '采购支出'),
 '按审核时间归属期内已审核有效采购订单的金额合计，是采购经营口径成交额。',
 '采购成交额 = 有效采购订单金额之和',
 JSON_ARRAY(
   JSON_OBJECT('name', '有效采购订单金额', 'tables', JSON_ARRAY('purchase_order'), 'acquisition', '筛选 deleted=0 且 status 为 APPROVED、PARTIAL_INBOUND、INBOUND_DONE 的采购订单，按 approved_at 归期；汇总 total_amount（单位分），展示前除以100得元；草稿、待审核、已取消不计。')
 ),
 JSON_ARRAY('按审核日归期，不使用创建日', '只统计 APPROVED、PARTIAL_INBOUND、INBOUND_DONE', '排除逻辑删除记录', '金额按分存储，展示前除以100', '系统未记录含税、未税、运费和折扣，不能编造'),
 '元', 'purchase', 1, 1, 0),

(1012, '在途采购量', JSON_ARRAY('在途量', '未入库采购量', '在途库存'),
 JSON_ARRAY('在途', '还没到货', '采购未入库', '到货量', '供给'),
 '已审核但尚未全部入库的采购订单剩余数量，用于判断未来到货供给；不是仓库锁定库存。',
 '在途采购量 = Σ (采购数量 − 累计已入库数量)',
 JSON_ARRAY(
   JSON_OBJECT('name', '采购订单未入库量', 'tables', JSON_ARRAY('purchase_order', 'purchase_order_item'), 'acquisition', '按 purchase_order_item.purchase_order_id = purchase_order.id 关联；筛选 purchase_order.deleted=0 且 status 为 APPROVED、PARTIAL_INBOUND；明细计算 quantity − inbound_qty（均×100，inbound_qty 是累计已入库量，不要双重减），按目标入库仓库、商品和单位分组，展示前除以100；明细表没有 deleted 列。')
 ),
 JSON_ARRAY('只统计 APPROVED 和 PARTIAL_INBOUND 状态', '累计已入库量不能重复扣减', '不把多张待确认入库单的计划量累加，避免重复计数', '在途采购量与仓库预占数量分开统计，不得相加', 'CANCELLED 不计入'),
 '商品单位', 'purchase', 1, 1, 0),

(1013, '订单履约率', JSON_ARRAY('按期交付率', '按时履约率'),
 JSON_ARRAY('按期发货', '交付准时', '履约', '按时出库'),
 '统计期间内按期出库的销售订单数占已出库销售订单数的比例，按出库确认日与客户要求交付日比较。',
 '订单履约率 = 按期出库订单数 ÷ 已出库订单数',
 JSON_ARRAY(
   JSON_OBJECT('name', '按期出库订单数', 'tables', JSON_ARRAY('sales_order', 'outbound_bill'), 'acquisition', '统计 sales_order.deleted=0 且 status=OUTBOUND_DONE 的订单，关联 outbound_bill 中 source_type=SALES_ORDER、source_id=sales_order.id、status=CONFIRMED、deleted=0 的出库单；按期定义为 DATE(outbound_bill.confirmed_at) 不晚于 sales_order.expected_delivery_date；按出库确认日期落在统计窗口，按订单去重计数。'),
   JSON_OBJECT('name', '已出库订单数', 'tables', JSON_ARRAY('sales_order', 'outbound_bill'), 'acquisition', '同一订单范围按订单去重计数，窗口与按期口径一致；样本少于20单时只作参考。')
 ),
 JSON_ARRAY('按期判断用出库确认日，不使用订单状态变更时间', '未出库订单不判延期，不纳入分母', '窗口与本次分析一致', '样本少于20单时只作参考', '按订单去重，不能按明细行重复计数'),
 '%', 'sales', 1, 1, 0);


-- 补充的 42 条项目指标；已有数据不覆盖。
INSERT IGNORE INTO ai_metric
(id, name, aliases, keywords, description, formula, dependencies, requirements, unit, module_code, status, version, deleted)
VALUES
(1014, '账面库存', JSON_ARRAY('账面库存量', '当前库存数量', '库存余额'), JSON_ARRAY('仓库现存量', '实有账面数量'), '当前仓库记录的商品余额，包含已锁定部分，不能直接作为可售量。', '账面库存 = 当前仓库该商品的账面结存数量', JSON_ARRAY(JSON_OBJECT('name', '账面库存余额', 'tables', JSON_ARRAY('warehouse_stock'), 'acquisition', '按 warehouse_stock.warehouse_id、warehouse_stock.product_id、warehouse_stock.unit_name 分组，读取 warehouse_stock.stock_qty 除以100。')), JSON_ARRAY('按商品和计量单位分别统计，不合计不同单位', '数量按库内值除以100还原', '按仓库分别展示，只取当前余额，不能当作历史时点快照'), '商品单位', 'warehouse', 1, 1, 0),
(1015, '锁定库存', JSON_ARRAY('锁定库存量', '库存锁定量', '预占库存'), JSON_ARRAY('库存预占', '已锁定数量'), '当前库存余额中已被预占的数量，仍在仓内，未必已出库。', '锁定库存 = 当前仓库该商品的已预占数量', JSON_ARRAY(JSON_OBJECT('name', '锁定库存余额', 'tables', JSON_ARRAY('warehouse_stock'), 'acquisition', '按 warehouse_stock.warehouse_id、warehouse_stock.product_id、warehouse_stock.unit_name 分组，读取 warehouse_stock.locked_qty 除以100。')), JSON_ARRAY('按商品和计量单位分别统计，不合计不同单位', '数量按库内值除以100还原', '按仓库分别展示，只取当前余额，不能当作历史时点快照'), '商品单位', 'warehouse', 1, 1, 0),
(1016, '有效销售订单数', JSON_ARRAY('销售订单数', '销售订单笔数'), JSON_ARRAY('销售单数', '审核通过的销售单据数'), '统计期间审核通过且当前有效的销售订单笔数。', '有效销售订单数 = 有效订单按单据去重计数', JSON_ARRAY(JSON_OBJECT('name', '有效销售订单', 'tables', JSON_ARRAY('sales_order'), 'acquisition', '筛选 sales_order.deleted=0 且 sales_order.status 属于 APPROVED、PARTIAL_OUTBOUND、OUTBOUND_DONE，按 sales_order.approved_at 在统计期间内归期。对 sales_order.id 去重计数。')), JSON_ARRAY('按审核时间归期，限已审核、部分履行及全部履行的有效订单', '剔除取消、已删除、草稿和待审核订单', '按单计数，关联明细时同一单只计一次'), '单', 'sales', 1, 1, 0),
(1017, '销售订购量', JSON_ARRAY('销售订单数量', '销售下单数量'), JSON_ARRAY('销售订货量', '销售订单商品数量'), '有效销售订单上约定的商品数量，按审核日统计，不代表已收发数量。', '销售订购量 = 有效订单明细订购数量之和', JSON_ARRAY(JSON_OBJECT('name', '订购明细', 'tables', JSON_ARRAY('sales_order', 'sales_order_item'), 'acquisition', '筛选 sales_order.deleted=0 且 sales_order.status 属于 APPROVED、PARTIAL_OUTBOUND、OUTBOUND_DONE，按 sales_order.approved_at 在统计期间内归期。按 sales_order_item.sales_order_id = sales_order.id 关联，按 sales_order_item.product_id、sales_order_item.unit_name 分组。汇总 sales_order_item.quantity 后除以100。')), JSON_ARRAY('按审核时间归期，限已审核、部分履行及全部履行的有效订单', '剔除取消、已删除、草稿和待审核订单', '按商品和计量单位分别统计，不合计不同单位', '数量按库内值除以100还原', '不扣已履行数量，不按订单笔数计算'), '商品单位', 'sales', 1, 1, 0),
(1018, '有效采购订单数', JSON_ARRAY('采购订单数', '采购订单笔数'), JSON_ARRAY('采购单数', '审核通过的采购单据数'), '统计期间审核通过且当前有效的采购订单笔数。', '有效采购订单数 = 有效订单按单据去重计数', JSON_ARRAY(JSON_OBJECT('name', '有效采购订单', 'tables', JSON_ARRAY('purchase_order'), 'acquisition', '筛选 purchase_order.deleted=0 且 purchase_order.status 属于 APPROVED、PARTIAL_INBOUND、INBOUND_DONE，按 purchase_order.approved_at 在统计期间内归期。对 purchase_order.id 去重计数。')), JSON_ARRAY('按审核时间归期，限已审核、部分履行及全部履行的有效订单', '剔除取消、已删除、草稿和待审核订单', '按单计数，关联明细时同一单只计一次'), '单', 'purchase', 1, 1, 0),
(1019, '采购订购量', JSON_ARRAY('采购订单数量', '采购下单数量'), JSON_ARRAY('采购订货量', '采购订单商品数量'), '有效采购订单上约定的商品数量，按审核日统计，不代表已收发数量。', '采购订购量 = 有效订单明细订购数量之和', JSON_ARRAY(JSON_OBJECT('name', '订购明细', 'tables', JSON_ARRAY('purchase_order', 'purchase_order_item'), 'acquisition', '筛选 purchase_order.deleted=0 且 purchase_order.status 属于 APPROVED、PARTIAL_INBOUND、INBOUND_DONE，按 purchase_order.approved_at 在统计期间内归期。按 purchase_order_item.purchase_order_id = purchase_order.id 关联，按 purchase_order_item.product_id、purchase_order_item.unit_name 分组。汇总 purchase_order_item.quantity 后除以100。')), JSON_ARRAY('按审核时间归期，限已审核、部分履行及全部履行的有效订单', '剔除取消、已删除、草稿和待审核订单', '按商品和计量单位分别统计，不合计不同单位', '数量按库内值除以100还原', '不扣已履行数量，不按订单笔数计算'), '商品单位', 'purchase', 1, 1, 0),
(1020, '采购入库量', JSON_ARRAY('采购入库数量', '实际采购入库量'), JSON_ARRAY('采购已入库数量', '采购收货数量'), '期间已确认采购入库的商品数量，包含合格和不合格部分。', '采购入库量 = 已确认采购入库合格数量 + 不合格数量', JSON_ARRAY(JSON_OBJECT('name', '已确认采购入库数量', 'tables', JSON_ARRAY('inbound_bill', 'inbound_bill_item'), 'acquisition', '按 inbound_bill_item.inbound_bill_id = inbound_bill.id 关联，筛选 inbound_bill.deleted=0、inbound_bill.status=CONFIRMED、inbound_bill.inbound_type=PURCHASE_IN，按 inbound_bill.confirmed_at 归期。按 inbound_bill_item.product_id 和 inbound_bill_item.unit_name 汇总 inbound_bill_item.qualified_qty 与 inbound_bill_item.defective_qty 之和后除以100。')), JSON_ARRAY('按商品和计量单位分别统计，不合计不同单位', '数量按库内值除以100还原', '按入库确认时间归期，排除销售退货和调整入库', '只计本次发生量，不叠加计划量或累计量'), '商品单位', 'purchase', 1, 1, 0),
(1021, '加权平均采购单价', JSON_ARRAY('平均采购单价', '采购均价'), JSON_ARRAY('采购加权均价', '平均采购价'), '在同一商品和单位内，按有效采购订单的订购数量加权计算采购单价。', '加权平均采购单价 = 各行采购单价与订购量乘积之和 ÷ 总订购量', JSON_ARRAY(JSON_OBJECT('name', '采购成交单价与数量', 'tables', JSON_ARRAY('purchase_order', 'purchase_order_item'), 'acquisition', '筛选 purchase_order.deleted=0 且 purchase_order.status 属于 APPROVED、PARTIAL_INBOUND、INBOUND_DONE，按 purchase_order.approved_at 在统计期间内归期。按 purchase_order_item.purchase_order_id = purchase_order.id 关联，按 purchase_order_item.product_id、purchase_order_item.unit_name 分组。将 purchase_order_item.unit_price 与 purchase_order_item.quantity 相乘后求和，除以总订购数量的库内值，再除以100将分换算为元。')), JSON_ARRAY('按审核时间归期，限已审核、部分履行及全部履行的有效订单', '剔除取消、已删除、草稿和待审核订单', '不同商品、单位分别计算，不对各行单价简单平均', '总订购量为零时不计算，不以参考采购价替代'), '元/商品单位', 'purchase', 1, 1, 0),
(1022, '销售退货申请量', JSON_ARRAY('销售申请退货量', '销售退货申请数量'), JSON_ARRAY('销售退货申请', '销售申请退货数量'), '期间创建的未取消销售退货单申请的商品数量。', '销售退货申请量 = 未取消退货单明细申请数量合计', JSON_ARRAY(JSON_OBJECT('name', '销售退货申请量', 'tables', JSON_ARRAY('return_order', 'return_order_item'), 'acquisition', '按 return_order_item.return_order_id = return_order.id 关联，筛选 return_order.deleted=0、return_order.status 不等于 CANCELLED、return_order.return_type=SALES_RETURN，按 return_order.create_time 归期。按 return_order_item.product_id 和 return_order_item.unit_name 汇总 return_order_item.requested_qty 后除以100。')), JSON_ARRAY('按退货单创建时间归期，剔除取消和已删除单据', '采用申请量，不以批准量或已执行量替代', '按商品和计量单位分别统计，不合计不同单位', '数量按库内值除以100还原'), '商品单位', 'return', 1, 1, 0),
(1023, '销售申请退货率', JSON_ARRAY('销售退货率', '销售退货申请率'), JSON_ARRAY('销售退货占比', '销售数量退货率'), '销售退货申请数量占同期已确认销售出库量的百分比，按申请口径衡量。', '销售申请退货率 = 销售退货申请量 ÷ 同期销售出库量 × 100%', JSON_ARRAY(JSON_OBJECT('name', '销售退货申请量', 'tables', JSON_ARRAY('return_order', 'return_order_item'), 'acquisition', '按 return_order_item.return_order_id = return_order.id 关联，筛选 return_order.deleted=0、return_order.status 不等于 CANCELLED、return_order.return_type=SALES_RETURN，按 return_order.create_time 归期。按 return_order_item.product_id 和 return_order_item.unit_name 汇总 return_order_item.requested_qty 后除以100。'), JSON_OBJECT('name', '已确认销售出库数量', 'tables', JSON_ARRAY('outbound_bill', 'outbound_bill_item'), 'acquisition', '按 outbound_bill_item.outbound_bill_id = outbound_bill.id 关联，筛选 outbound_bill.deleted=0、outbound_bill.status=CONFIRMED、outbound_bill.outbound_type=SALES_OUT，按 outbound_bill.confirmed_at 归期。按 outbound_bill_item.product_id 和 outbound_bill_item.unit_name 汇总 outbound_bill_item.current_qty 后除以100。')), JSON_ARRAY('按退货单创建时间归期，剔除取消和已删除单据', '采用申请量，不以批准量或已执行量替代', '分子、分母按同一时间范围、商品和单位分别汇总后再相除，避免明细相乘', '分母按确认日归期，为零或缺失时只给申请量，不给比率', '区分销售和采购，不合并为总退货率'), '%', 'return', 1, 1, 0),
(1024, '采购退货申请量', JSON_ARRAY('采购申请退货量', '采购退货申请数量'), JSON_ARRAY('采购退货申请', '采购申请退货数量'), '期间创建的未取消采购退货单申请的商品数量。', '采购退货申请量 = 未取消退货单明细申请数量合计', JSON_ARRAY(JSON_OBJECT('name', '采购退货申请量', 'tables', JSON_ARRAY('return_order', 'return_order_item'), 'acquisition', '按 return_order_item.return_order_id = return_order.id 关联，筛选 return_order.deleted=0、return_order.status 不等于 CANCELLED、return_order.return_type=PURCHASE_RETURN，按 return_order.create_time 归期。按 return_order_item.product_id 和 return_order_item.unit_name 汇总 return_order_item.requested_qty 后除以100。')), JSON_ARRAY('按退货单创建时间归期，剔除取消和已删除单据', '采用申请量，不以批准量或已执行量替代', '按商品和计量单位分别统计，不合计不同单位', '数量按库内值除以100还原'), '商品单位', 'return', 1, 1, 0),
(1025, '采购申请退货率', JSON_ARRAY('采购退货率', '采购退货申请率'), JSON_ARRAY('采购退货占比', '采购数量退货率'), '采购退货申请数量占同期已确认采购入库量的百分比，按申请口径衡量。', '采购申请退货率 = 采购退货申请量 ÷ 同期采购入库量 × 100%', JSON_ARRAY(JSON_OBJECT('name', '采购退货申请量', 'tables', JSON_ARRAY('return_order', 'return_order_item'), 'acquisition', '按 return_order_item.return_order_id = return_order.id 关联，筛选 return_order.deleted=0、return_order.status 不等于 CANCELLED、return_order.return_type=PURCHASE_RETURN，按 return_order.create_time 归期。按 return_order_item.product_id 和 return_order_item.unit_name 汇总 return_order_item.requested_qty 后除以100。'), JSON_OBJECT('name', '已确认采购入库数量', 'tables', JSON_ARRAY('inbound_bill', 'inbound_bill_item'), 'acquisition', '按 inbound_bill_item.inbound_bill_id = inbound_bill.id 关联，筛选 inbound_bill.deleted=0、inbound_bill.status=CONFIRMED、inbound_bill.inbound_type=PURCHASE_IN，按 inbound_bill.confirmed_at 归期。按 inbound_bill_item.product_id 和 inbound_bill_item.unit_name 汇总 inbound_bill_item.qualified_qty 与 inbound_bill_item.defective_qty 之和后除以100。')), JSON_ARRAY('按退货单创建时间归期，剔除取消和已删除单据', '采用申请量，不以批准量或已执行量替代', '分子、分母按同一时间范围、商品和单位分别汇总后再相除，避免明细相乘', '分母按确认日归期，为零或缺失时只给申请量，不给比率', '区分销售和采购，不合并为总退货率'), '%', 'return', 1, 1, 0),
(1026, '销售已执行退货量', JSON_ARRAY('销售实际退货量'), JSON_ARRAY('销售实际已执行数量'), '统计所选期间创建、未取消的销售退货单截至查询时的实际已执行数量。', '销售已执行退货量 = 对应退货明细实际已执行数量合计', JSON_ARRAY(JSON_OBJECT('name', '实际已执行数量', 'tables', JSON_ARRAY('return_order', 'return_order_item'), 'acquisition', '按 return_order_item.return_order_id = return_order.id 关联，筛选 return_order.deleted=0、return_order.status 不等于 CANCELLED、return_order.return_type=SALES_RETURN，按 return_order.create_time 归期。按 return_order_item.product_id 和 return_order_item.unit_name 汇总 return_order_item.processed_qty 后除以100。')), JSON_ARRAY('按商品和计量单位分别统计，不合计不同单位', '数量按库内值除以100还原', '按退货单创建日期选择单据，结果为当前累计值，不能作为期内出入库发生量', '不以申请量代替，采购与销售分别统计'), '商品单位', 'return', 1, 1, 0),
(1027, '销售已审批退货量', JSON_ARRAY('销售批准退货量'), JSON_ARRAY('销售已批准数量'), '统计所选期间创建、未取消的销售退货单截至查询时的已批准数量。', '销售已审批退货量 = 对应退货明细已批准数量合计', JSON_ARRAY(JSON_OBJECT('name', '已批准数量', 'tables', JSON_ARRAY('return_order', 'return_order_item'), 'acquisition', '按 return_order_item.return_order_id = return_order.id 关联，筛选 return_order.deleted=0、return_order.status 不等于 CANCELLED、return_order.return_type=SALES_RETURN，按 return_order.create_time 归期。按 return_order_item.product_id 和 return_order_item.unit_name 汇总 return_order_item.approved_qty 后除以100。')), JSON_ARRAY('按商品和计量单位分别统计，不合计不同单位', '数量按库内值除以100还原', '按退货单创建日期选择单据，结果为当前累计值，不能作为期内出入库发生量', '不以申请量代替，采购与销售分别统计'), '商品单位', 'return', 1, 1, 0),
(1028, '采购已执行退货量', JSON_ARRAY('采购实际退货量'), JSON_ARRAY('采购实际已执行数量'), '统计所选期间创建、未取消的采购退货单截至查询时的实际已执行数量。', '采购已执行退货量 = 对应退货明细实际已执行数量合计', JSON_ARRAY(JSON_OBJECT('name', '实际已执行数量', 'tables', JSON_ARRAY('return_order', 'return_order_item'), 'acquisition', '按 return_order_item.return_order_id = return_order.id 关联，筛选 return_order.deleted=0、return_order.status 不等于 CANCELLED、return_order.return_type=PURCHASE_RETURN，按 return_order.create_time 归期。按 return_order_item.product_id 和 return_order_item.unit_name 汇总 return_order_item.processed_qty 后除以100。')), JSON_ARRAY('按商品和计量单位分别统计，不合计不同单位', '数量按库内值除以100还原', '按退货单创建日期选择单据，结果为当前累计值，不能作为期内出入库发生量', '不以申请量代替，采购与销售分别统计'), '商品单位', 'return', 1, 1, 0),
(1029, '采购已审批退货量', JSON_ARRAY('采购批准退货量'), JSON_ARRAY('采购已批准数量'), '统计所选期间创建、未取消的采购退货单截至查询时的已批准数量。', '采购已审批退货量 = 对应退货明细已批准数量合计', JSON_ARRAY(JSON_OBJECT('name', '已批准数量', 'tables', JSON_ARRAY('return_order', 'return_order_item'), 'acquisition', '按 return_order_item.return_order_id = return_order.id 关联，筛选 return_order.deleted=0、return_order.status 不等于 CANCELLED、return_order.return_type=PURCHASE_RETURN，按 return_order.create_time 归期。按 return_order_item.product_id 和 return_order_item.unit_name 汇总 return_order_item.approved_qty 后除以100。')), JSON_ARRAY('按商品和计量单位分别统计，不合计不同单位', '数量按库内值除以100还原', '按退货单创建日期选择单据，结果为当前累计值，不能作为期内出入库发生量', '不以申请量代替，采购与销售分别统计'), '商品单位', 'return', 1, 1, 0),
(1030, '逾期未发量', JSON_ARRAY('超期未发货数量', '逾期未出库量'), JSON_ARRAY('销售超期未发', '待发逾期数量'), '已过预计交付日但仍未发出的有效销售订单剩余数量。', '逾期未发量 = 逾期明细订购数量与累计出库数量的差额合计', JSON_ARRAY(JSON_OBJECT('name', '逾期待发明细', 'tables', JSON_ARRAY('sales_order', 'sales_order_item'), 'acquisition', '按 sales_order_item.sales_order_id = sales_order.id 关联，限定 sales_order.deleted=0、sales_order.status 属于 SUBMITTED、APPROVED、PARTIAL_OUTBOUND，sales_order.expected_delivery_date 早于业务日。按 sales_order.warehouse_id、sales_order_item.product_id 和 sales_order_item.unit_name 汇总 sales_order_item.quantity 减 sales_order_item.outbound_qty，结果除以100。')), JSON_ARRAY('按商品和计量单位分别统计，不合计不同单位', '数量按库内值除以100还原', '当天到期不算逾期，未填交付日单列', '不能以锁定量代替订购量'), '商品单位', 'sales', 1, 1, 0),
(1031, '成交客户数', JSON_ARRAY('下单客户数', '有效成交客户数'), JSON_ARRAY('成交客户数量', '购买客户数'), '以统计期间内审核通过且当前有效的销售订单计算成交客户数。', '成交客户数 = 有效销售订单按客户去重计数', JSON_ARRAY(JSON_OBJECT('name', '有效销售订单', 'tables', JSON_ARRAY('sales_order'), 'acquisition', '限定 sales_order.deleted=0、sales_order.status 属于 APPROVED、PARTIAL_OUTBOUND、OUTBOUND_DONE，按 sales_order.approved_at 归期。按 sales_order.customer_id 去重计数。')), JSON_ARRAY('按审核日统计，排除已取消和已删除订单', '同一客户跨多单只计一次，不等同启用客户数'), '户', 'sales', 1, 1, 0),
(1032, '销售单均金额', JSON_ARRAY('平均销售订单金额', '销售订单均价'), JSON_ARRAY('每单销售金额', '单均销售额'), '以统计期间内审核通过且当前有效的销售订单计算销售单均金额。', '销售单均金额 = 有效销售订单金额合计 ÷ 有效销售订单数', JSON_ARRAY(JSON_OBJECT('name', '有效销售订单', 'tables', JSON_ARRAY('sales_order'), 'acquisition', '限定 sales_order.deleted=0、sales_order.status 属于 APPROVED、PARTIAL_OUTBOUND、OUTBOUND_DONE，按 sales_order.approved_at 归期。汇总 sales_order.total_amount 除以100换算为元，再除以去重后的 sales_order.id 数量。')), JSON_ARRAY('按审核日统计，排除已取消和已删除订单', '没有有效订单时不计算', '按订单笔数作为分母，不按客户数计算'), '元/单', 'sales', 1, 1, 0),
(1033, '延期交付采购单数', JSON_ARRAY('采购延期订单数', '延期到货单数'), JSON_ARRAY('采购延期交付', '采购延期订单数'), '只统计已整单收齐且晚于承诺日的采购订单。', '延期交付采购单数 = 整单收齐日期晚于预计到货日的采购订单数', JSON_ARRAY(JSON_OBJECT('name', '已收齐的延期订单', 'tables', JSON_ARRAY('purchase_order'), 'acquisition', '筛选 purchase_order.deleted=0、purchase_order.status=INBOUND_DONE，按 purchase_order.fully_received_at 归期，取整单收齐日期晚于 purchase_order.expected_arrival_date 的订单。按 purchase_order.id 去重计数。')), JSON_ARRAY('承诺日当天收齐算按时', '未完全入库订单另列，不计入延期样本', '日期缺失时单列，无延期样本时均值不可算'), '单', 'purchase', 1, 1, 0),
(1034, '采购平均延期天数', JSON_ARRAY('平均到货延期天数', '平均延迟交付天数'), JSON_ARRAY('采购延期交付', '平均到货延期天数'), '只统计已整单收齐且晚于承诺日的采购订单。', '采购平均延期天数 = 延期订单的延期自然日总和 ÷ 延期订单数', JSON_ARRAY(JSON_OBJECT('name', '已收齐的延期订单', 'tables', JSON_ARRAY('purchase_order'), 'acquisition', '筛选 purchase_order.deleted=0、purchase_order.status=INBOUND_DONE，按 purchase_order.fully_received_at 归期，取整单收齐日期晚于 purchase_order.expected_arrival_date 的订单。按每张订单的完全入库日期减预计到货日，取自然日差的算术平均。')), JSON_ARRAY('承诺日当天收齐算按时', '未完全入库订单另列，不计入延期样本', '日期缺失时单列，无延期样本时均值不可算'), '天', 'purchase', 1, 1, 0),
(1035, '逾期未到采购单数', JSON_ARRAY('逾期未收齐订单数', '采购逾期未到单数'), JSON_ARRAY('采购未到货逾期', '到期未收齐'), '预计到货日已过但尚未完全入库的采购单数量。', '逾期未到采购单数 = 到货日早于业务日且待入库或部分入库的订单数', JSON_ARRAY(JSON_OBJECT('name', '逾期在途订单', 'tables', JSON_ARRAY('purchase_order'), 'acquisition', '限定 purchase_order.deleted=0、purchase_order.status 属于 APPROVED、PARTIAL_INBOUND，purchase_order.expected_arrival_date 早于业务日，按 purchase_order.id 去重计数。')), JSON_ARRAY('到期当天不算逾期，日期为空单列', '与已完成的延期交付分开统计'), '单', 'purchase', 1, 1, 0),
(1036, '期内可信可达采购量', JSON_ARRAY('可信在途量', '可达采购量'), JSON_ARRAY('到期可用供应', '预计可到货量'), '当前在途采购中预计可于目标截止日前或当天到达的可靠供应量。', '期内可信可达采购量 = 符合预计到货时间的采购剩余量合计', JSON_ARRAY(JSON_OBJECT('name', '可信在途供应', 'tables', JSON_ARRAY('purchase_order', 'purchase_order_item'), 'acquisition', '按 purchase_order_item.purchase_order_id = purchase_order.id 关联，筛选 purchase_order.deleted=0、purchase_order.status 属于 APPROVED、PARTIAL_INBOUND，purchase_order.expected_arrival_date 在业务日至目标截止日之间，按 purchase_order.warehouse_id、purchase_order_item.product_id 和 purchase_order_item.unit_name 汇总 purchase_order_item.quantity 减 purchase_order_item.inbound_qty 后除以100。')), JSON_ARRAY('按商品和计量单位分别统计，不合计不同单位', '数量按库内值除以100还原', '按仓库分别统计，包含业务日至未来窗口起点前可达的部分', '逾期未到和日期缺失列为不确定供应，默认排除'), '商品单位', 'purchase', 1, 1, 0),
(1037, '净缺口', JSON_ARRAY('采购净缺口', '需求净缺口'), JSON_ARRAY('未来供应不足', '缺多少货'), '未来窗口内新增需求扣除可用库存和可信供应后的短缺量。', '净缺口 = 最大值（0，新增需求 − 当前可用库存 − 期内可信可达采购量）', JSON_ARRAY(JSON_OBJECT('name', '窗口新增需求', 'tables', JSON_ARRAY(), 'acquisition', '使用用户明确提供或已确认的同仓同商品预测需求，注明需求窗口与来源，剔除已由锁定量覆盖的重复需求。'), JSON_OBJECT('name', '待发需求下限', 'tables', JSON_ARRAY('sales_order', 'sales_order_item'), 'acquisition', '按 sales_order.id = sales_order_item.sales_order_id 关联，限定 sales_order.deleted=0、sales_order.status 属于 SUBMITTED、APPROVED、PARTIAL_OUTBOUND，按 sales_order.expected_delivery_date 选窗口。按 sales_order.warehouse_id、sales_order_item.product_id、sales_order_item.unit_name 汇总 sales_order_item.quantity 减 sales_order_item.outbound_qty 后除以100。'), JSON_OBJECT('name', '当前可用库存', 'tables', JSON_ARRAY('warehouse_stock'), 'acquisition', '按 warehouse_stock.warehouse_id、warehouse_stock.product_id、warehouse_stock.unit_name 读取 warehouse_stock.stock_qty 与 warehouse_stock.locked_qty 的差值，除以100。'), JSON_OBJECT('name', '可信在途供应', 'tables', JSON_ARRAY('purchase_order', 'purchase_order_item'), 'acquisition', '按 purchase_order_item.purchase_order_id = purchase_order.id 关联，筛选 purchase_order.deleted=0、purchase_order.status 属于 APPROVED、PARTIAL_INBOUND，purchase_order.expected_arrival_date 在业务日至目标截止日之间，按 purchase_order.warehouse_id、purchase_order_item.product_id 和 purchase_order_item.unit_name 汇总 purchase_order_item.quantity 减 purchase_order_item.inbound_qty 后除以100。')), JSON_ARRAY('按商品和计量单位分别统计，不合计不同单位', '数量按库内值除以100还原', '按仓库分别计算，各数据源先聚合再关联', '不加入安全库存或期末目标，不重复扣已锁需求', '逾期未到与日期不明的在途默认排除', '缺少预测时仅以未发销售订单剩余量作确定需求下限并注明，已锁部分不得重复扣减'), '商品单位', 'purchase', 1, 1, 0),
(1038, '启用客户数', JSON_ARRAY('有效客户数', '在用客户数'), JSON_ARRAY('启用客户数量'), '当前未删除且处于启用状态的客户档案数。', '启用客户数 = 启用且未删除的档案去重计数', JSON_ARRAY(JSON_OBJECT('name', '客户档案', 'tables', JSON_ARRAY('customer'), 'acquisition', '限定 customer.deleted=0 且 customer.status=1，按 customer.id 去重计数。')), JSON_ARRAY('使用当前档案状态', '不以是否成交判断启用', '不能由当前状态推断历史时点数量'), '户', 'customer', 1, 1, 0),
(1039, '启用供应商数', JSON_ARRAY('有效供应商数', '在用供应商数'), JSON_ARRAY('启用供应商数量'), '当前未删除且处于启用状态的供应商档案数。', '启用供应商数 = 启用且未删除的档案去重计数', JSON_ARRAY(JSON_OBJECT('name', '供应商档案', 'tables', JSON_ARRAY('supplier'), 'acquisition', '限定 supplier.deleted=0 且 supplier.status=1，按 supplier.id 去重计数。')), JSON_ARRAY('使用当前档案状态', '不以是否成交判断启用', '不能由当前状态推断历史时点数量'), '家', 'supplier', 1, 1, 0),
(1040, '启用产品数', JSON_ARRAY('有效产品数', '在用产品数'), JSON_ARRAY('启用产品数量'), '当前未删除且处于启用状态的产品档案数。', '启用产品数 = 启用且未删除的档案去重计数', JSON_ARRAY(JSON_OBJECT('name', '产品档案', 'tables', JSON_ARRAY('product'), 'acquisition', '限定 product.deleted=0 且 product.status=1，按 product.id 去重计数。')), JSON_ARRAY('使用当前档案状态', '不以是否成交判断启用', '不能由当前状态推断历史时点数量'), '种', 'product', 1, 1, 0),
(1041, '客户信用额度', JSON_ARRAY('授信额度', '客户授信额'), JSON_ARRAY('信用限额', '客户额度'), '客户档案维护的名义信用额度。', '客户信用额度 = 客户档案登记额度', JSON_ARRAY(JSON_OBJECT('name', '档案额度', 'tables', JSON_ARRAY('customer'), 'acquisition', '按 customer.id 读取 customer.deleted=0 的 customer.credit_limit 除以100，区分 customer.status 启停状态。')), JSON_ARRAY('按客户分别展示', '下单流程没有自动扣减或占用额度，不推断可用信用、欠款或应收余额'), '元', 'customer', 1, 1, 0),
(1042, '安全库存', JSON_ARRAY('安全库存量', '安全线阈值'), JSON_ARRAY('产品安全库存'), '当前产品档案中的安全库存。', '安全库存 = 产品档案登记的安全库存', JSON_ARRAY(JSON_OBJECT('name', '安全库存', 'tables', JSON_ARRAY('product'), 'acquisition', '按 product.id 读取 product.deleted=0 的 product.safety_stock_qty 除以100，区分 product.status 启停状态。')), JSON_ARRAY('同一产品的阈值不区分仓库，不跨仓叠加，不等同最小起订量', '缺失时标记未知，不用零替代', '按产品和单位展示'), '商品单位', 'product', 1, 1, 0),
(1043, '参考采购价', JSON_ARRAY('产品参考进价', '采购参考价'), JSON_ARRAY('产品参考采购价'), '当前产品档案中的参考采购价。', '参考采购价 = 产品档案登记的参考采购价', JSON_ARRAY(JSON_OBJECT('name', '参考采购价', 'tables', JSON_ARRAY('product'), 'acquisition', '按 product.id 读取 product.deleted=0 的 product.reference_purchase_price 除以100，区分 product.status 启停状态。')), JSON_ARRAY('不作为实际库存成本、最新报价或成交价', '缺失时标记未知，不用零替代', '按产品和单位展示'), '元/商品单位', 'product', 1, 1, 0),
(1044, '参考销售价', JSON_ARRAY('产品参考售价', '销售参考价'), JSON_ARRAY('产品参考销售价'), '当前产品档案中的参考销售价。', '参考销售价 = 产品档案登记的参考销售价', JSON_ARRAY(JSON_OBJECT('name', '参考销售价', 'tables', JSON_ARRAY('product'), 'acquisition', '按 product.id 读取 product.deleted=0 的 product.reference_sale_price 除以100，区分 product.status 启停状态。')), JSON_ARRAY('不作为订单成交价或实际收入', '缺失时标记未知，不用零替代', '按产品和单位展示'), '元/商品单位', 'product', 1, 1, 0),
(1045, '安全线覆盖率', JSON_ARRAY('安全库存覆盖率', '安全库存达标率'), JSON_ARRAY('库存达标比例', '安全线达标'), '当前仓库有安全库存定义的产品中可用库存达到阈值的产品比例。', '安全线覆盖率 = 可用量不低于安全库存的产品数 ÷ 有安全库存定义的产品数 × 100%', JSON_ARRAY(JSON_OBJECT('name', '当前可用库存', 'tables', JSON_ARRAY('warehouse_stock'), 'acquisition', '按 warehouse_stock.warehouse_id、warehouse_stock.product_id、warehouse_stock.unit_name 读取 warehouse_stock.stock_qty 与 warehouse_stock.locked_qty 的差值，除以100。'), JSON_OBJECT('name', '有安全库存的产品', 'tables', JSON_ARRAY('product', 'warehouse_stock'), 'acquisition', '按 warehouse_stock.product_id = product.id 关联，限定 product.deleted=0、product.status=1、product.safety_stock_qty 非空。按 warehouse_stock.warehouse_id 分仓统计不同产品，阈值按库内值除以100。')), JSON_ARRAY('每仓以有库存记录的产品为样本，缺记录不推断为零', '未定义安全库存的产品单列', '分母为零不计算', '恰好达到安全线算达标'), '%', 'warehouse', 1, 1, 0),
(1046, '供应商综合分', JSON_ARRAY('供应商综合评分', '供应商总分'), JSON_ARRAY('供应商综合评分', '供应商总分'), '供应商综合分为系统当前记录的百分制评分。', '供应商综合分 = 价格分 × 30% + 交付分 × 30% + 质量分 × 30% + 服务分 × 10%', JSON_ARRAY(JSON_OBJECT('name', '供应商综合分', 'tables', JSON_ARRAY('supplier'), 'acquisition', '按 supplier.id 读取 supplier.deleted=0 的 supplier.overall_score 除以100，区分 supplier.status 启停状态。')), JSON_ARRAY('任一分项为空则综合分未知，不重新分配权重，区分产品推荐分', '以系统当前评分为准，空值表示样本不足或未设定，不得填零', '不能代替历史快照'), '分', 'supplier', 1, 1, 0),
(1047, '供应商价格分', JSON_ARRAY('供应商价格评分'), JSON_ARRAY('供应商价格评分'), '供应商价格分为系统当前记录的百分制评分。', '供应商价格分 = 各有效产品价格分与样本金额乘积之和 ÷ 有效样本总金额', JSON_ARRAY(JSON_OBJECT('name', '供应商价格分', 'tables', JSON_ARRAY('supplier'), 'acquisition', '按 supplier.id 读取 supplier.deleted=0 的 supplier.price_score 除以100，区分 supplier.status 启停状态。')), JSON_ARRAY('按近180天样本金额加权，仅启用且价格分有效、样本金额为正的供货关系参与', '单品价格分为参考采购价除以有效报价乘100，最高100分', '以系统当前评分为准，空值表示样本不足或未设定，不得填零', '不能代替历史快照'), '分', 'supplier', 1, 1, 0),
(1048, '供应商质量分', JSON_ARRAY('供应商质量评分'), JSON_ARRAY('供应商质量评分'), '供应商质量分为系统当前记录的百分制评分。', '供应商质量分 = 合格金额 ÷ 合格与不合格金额之和 × 100', JSON_ARRAY(JSON_OBJECT('name', '供应商质量分', 'tables', JSON_ARRAY('supplier'), 'acquisition', '按 supplier.id 读取 supplier.deleted=0 的 supplier.quality_score 除以100，区分 supplier.status 启停状态。')), JSON_ARRAY('按含业务日的近180天完全入库样本，以质检数量乘入库单价计算金额，不按订单总金额估算', '以系统当前评分为准，空值表示样本不足或未设定，不得填零', '不能代替历史快照'), '分', 'supplier', 1, 1, 0),
(1049, '供应商交付分', JSON_ARRAY('供应商交付评分'), JSON_ARRAY('供应商交付评分'), '供应商交付分为系统当前记录的百分制评分。', '供应商交付分 = 最大值（0，100 ×（1 − 罚额合计 ÷ 到期应交金额合计））', JSON_ARRAY(JSON_OBJECT('name', '供应商交付分', 'tables', JSON_ARRAY('supplier'), 'acquisition', '按 supplier.id 读取 supplier.deleted=0 的 supplier.delivery_score 除以100，区分 supplier.status 启停状态。')), JSON_ARRAY('按业务日前180天的到期应交订单，不含当天', '待入库、部分及全部入库参与，取消排除', '不同于已收齐订单延期统计', '以系统当前评分为准，空值表示样本不足或未设定，不得填零', '不能代替历史快照'), '分', 'supplier', 1, 1, 0),
(1050, '供应商服务分', JSON_ARRAY('供应商服务评分'), JSON_ARRAY('供应商服务评分'), '供应商服务分为系统当前记录的百分制评分。', '供应商服务分 = 人工维护的服务评分', JSON_ARRAY(JSON_OBJECT('name', '供应商服务分', 'tables', JSON_ARRAY('supplier'), 'acquisition', '按 supplier.id 读取 supplier.deleted=0 的 supplier.service_score 除以100，区分 supplier.status 启停状态。')), JSON_ARRAY('不从交付记录推测人工评价', '以系统当前评分为准，空值表示样本不足或未设定，不得填零', '不能代替历史快照'), '分', 'supplier', 1, 1, 0),
(1051, '产品供货推荐分', JSON_ARRAY('供应商产品推荐分', '供货推荐评分'), JSON_ARRAY('供应商产品推荐分', '供货推荐评分'), '按供应商和产品的供货关系查询产品供货推荐分。', '产品供货推荐分 = 产品价格分 × 30% + 供应商交付分 × 30% + 产品质量分 × 30% + 供应商服务分 × 10%', JSON_ARRAY(JSON_OBJECT('name', '产品供货推荐分', 'tables', JSON_ARRAY('supplier_product'), 'acquisition', '限定 supplier_product.deleted=0 且 supplier_product.status=1，按 supplier_product.supplier_id 和 supplier_product.product_id 读取 supplier_product.recommend_score 除以100。核验 supplier_product.score_status 为 READY。')), JSON_ARRAY('分项不全不重分权重，未就绪不参与排名', '不以采购审核时快照替代', '无有效记录时标记未知，不能用零替代'), '分', 'supplier', 1, 1, 0),
(1052, '最小起订量', JSON_ARRAY('供应商起订量', '最低订购量', 'MOQ'), JSON_ARRAY('供应商起订量', '最低订购量', 'MOQ'), '按供应商和产品的供货关系查询最小起订量。', '最小起订量 = 该供应商对该商品设定的起订下限', JSON_ARRAY(JSON_OBJECT('name', '最小起订量', 'tables', JSON_ARRAY('supplier_product'), 'acquisition', '限定 supplier_product.deleted=0 且 supplier_product.status=1，按 supplier_product.supplier_id 和 supplier_product.product_id 读取 supplier_product.min_order_qty 除以100。')), JSON_ARRAY('起订量不是包装倍数，下单时不强制校验，按商品数量精度处理', '无有效记录时标记未知，不能用零替代'), '商品单位', 'supplier', 1, 1, 0),
(1053, '有效采购报价', JSON_ARRAY('供应商当前报价', '供货报价'), JSON_ARRAY('供应商当前报价', '供货报价'), '按供应商和产品的供货关系查询有效采购报价。', '有效采购报价 = 当前有效期内的人工报价', JSON_ARRAY(JSON_OBJECT('name', '有效采购报价', 'tables', JSON_ARRAY('supplier_product'), 'acquisition', '限定 supplier_product.deleted=0 且 supplier_product.status=1，按 supplier_product.supplier_id 和 supplier_product.product_id 读取 supplier_product.quoted_purchase_price 除以100。核验 supplier_product.quote_valid_until 和报价正值。')), JSON_ARRAY('必须为正且截止日不早于业务日', '到期当天仍有效', '过期或缺失不可用', '无有效记录时标记未知，不能用零替代'), '元/商品单位', 'supplier', 1, 1, 0),
(1054, '最近采购成交价', JSON_ARRAY('最近采购单价', '最近进货价'), JSON_ARRAY('最近采购单价', '最近进货价'), '按供应商和产品的供货关系查询最近采购成交价。', '最近采购成交价 = 最近一次已确认采购入库对应的成交单价', JSON_ARRAY(JSON_OBJECT('name', '最近采购成交价', 'tables', JSON_ARRAY('supplier_product'), 'acquisition', '限定 supplier_product.deleted=0 且 supplier_product.status=1，按 supplier_product.supplier_id 和 supplier_product.product_id 读取 supplier_product.latest_purchase_price 除以100。同时读取 supplier_product.last_purchase_at。')), JSON_ARRAY('同步注明对应的最近成交时间', '不以人工报价或订单创建时间代替', '无有效记录时标记未知，不能用零替代'), '元/商品单位', 'supplier', 1, 1, 0),
(1055, '平均到货周期', JSON_ARRAY('平均到货天数', '采购平均交期'), JSON_ARRAY('平均到货天数', '采购平均交期'), '按供应商和产品的供货关系查询平均到货周期。', '平均到货周期 = 近180天整单收齐样本按金额加权的到货周期', JSON_ARRAY(JSON_OBJECT('name', '平均到货周期', 'tables', JSON_ARRAY('supplier_product'), 'acquisition', '限定 supplier_product.deleted=0 且 supplier_product.status=1，按 supplier_product.supplier_id 和 supplier_product.product_id 读取 supplier_product.avg_delivery_days。')), JSON_ARRAY('只用作历史参考，不代表本次承诺交期，按原值读取天数', '无有效记录时标记未知，不能用零替代'), '天', 'supplier', 1, 1, 0);
