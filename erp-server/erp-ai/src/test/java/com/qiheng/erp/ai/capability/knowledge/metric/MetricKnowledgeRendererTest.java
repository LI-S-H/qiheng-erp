package com.qiheng.erp.ai.capability.knowledge.metric;



import com.qiheng.erp.ai.agent.knowledge.renderer.MetricKnowledgeRenderer;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDependency;
import com.qiheng.erp.ai.shared.text.TokenEstimator;
import org.junit.jupiter.api.Test;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class MetricKnowledgeRendererTest {

    @Test
    void tableOnlyAuthorizationAcceptsColumnsOfAllowedTablesAndRejectsInvalidDeclarations() {
        var guard = MetricContentGuard.forTables(Set.of("stock_bill"));
        assertThat(guard.canUseDependency(new MetricDependency("数量", List.of("stock_bill"),
                "读取 stock_bill.change_qty"))).isTrue();
        assertThat(guard.canUseDependency(new MetricDependency("数量", List.of("product"), "读取产品"))).isFalse();
        assertThat(guard.canUseDependency(new MetricDependency("窗口需求", List.of(), "用户提供"))).isTrue();
        assertThat(guard.canUseDependency(new MetricDependency("错误", List.of(""), "用户提供"))).isFalse();
        assertThat(guard.canUseDependency(new MetricDependency("错误声明", List.of("stock_bill"),
                "读取 product.id"))).isFalse();
        assertThat(guard.checkText("读取 warehouse_stock.locked_qty", List.of()).safe()).isFalse();
        assertThat(guard.checkText("按用户提供的需求计算", List.of()).safe()).isTrue();
        var catalogGuard = MetricContentGuard.forTables(Set.of("stock_bill"), Map.of(),
                Set.of("stock_bill", "sales_order"), Set.of("change_qty"));
        assertThat(catalogGuard.canUseDependency(new MetricDependency("错误", List.of("stock_bill"),
                "读取 sales_order 表"))).isFalse();
        assertThat(catalogGuard.canUseDependency(new MetricDependency("错误", List.of("stock_bill"),
                "读取 SALES_ORDER 表"))).isFalse();
        assertThat(catalogGuard.checkText("读取 SALES_ORDER 表", List.of()).safe()).isFalse();
        assertThat(catalogGuard.canUseDependency(new MetricDependency("未知", List.of("stock_bill"),
                "读取 secret_orders 表"))).isFalse();
        assertThat(catalogGuard.canUseDependency(new MetricDependency("数量", List.of("stock_bill"),
                "读取 stock_bill.change_qty"))).isTrue();
        var enumGuard = MetricContentGuard.forTables(Set.of("outbound_bill"), Map.of(),
                Set.of("outbound_bill", "sales_order"), Set.of("source_type"));
        assertThat(enumGuard.canUseDependency(new MetricDependency("来源", List.of("outbound_bill"),
                "筛选 source_type=SALES_ORDER"))).isTrue();
    }

    @Test
    void tableOnlyRendererHidesUnauthorizedDependencyButKeepsAuthorizedFields() {
        var definition = new MetricDefinition(10L, "测试指标", "业务说明", "业务公式",
                List.of(new MetricDependency("已授权", List.of("stock_bill"), "读取 stock_bill.change_qty"),
                        new MetricDependency("受限", List.of("product"), "读取 product.id")),
                List.of(), "件", "warehouse", 1, 1);
        String text = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_SQL, Map.of(10L, definition),
                Set.of("stock_bill"), Map.of(), 4000, 0, List.of(), Set.of(10L), true,
                Set.of("stock_bill", "product"), Set.of("change_qty", "id")).text();
        assertThat(text).contains("stock_bill.change_qty").doesNotContain("product.id");
    }

    @Test
    void tableOnlyModeKeepsUserProvidedDemandWhenAlternateSalesPathIsRestricted() {
        var definition = new MetricDefinition(1037L, "净缺口", "未来需求缺口", "新增需求减可用库存和可信供应",
                List.of(new MetricDependency("用户提供的需求", List.of(), "使用用户提供的需求"),
                        new MetricDependency("待发订单下限", List.of("sales_order"), "读取 sales_order.id"),
                        new MetricDependency("可用库存", List.of("warehouse_stock"), "读取 warehouse_stock.stock_qty")),
                List.of(), "件", "warehouse", 1, 1);
        String text = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_ANALYSIS,
                Map.of(1037L, definition), Set.of("warehouse_stock"), Map.of(), 4000, 0,
                List.of(), Set.of(1037L), true, Set.of("warehouse_stock", "sales_order"),
                Set.of("stock_qty", "id")).text();
        assertThat(text).contains("使用用户提供的需求", "warehouse_stock.stock_qty", "根据可用输入判断")
                .doesNotContain("sales_order.id", "不能据此计算");
    }

    @Test
    void rendersHistoricalAndNewMetricsInSeparateGroups() {
        var definitions = Map.of(1L, metric(1, "历史指标"), 2L, metric(2, "新增指标"));
        var result = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, definitions,
                Set.of("stock_bill"), columns("stock_bill:confirmed_at,change_qty"),
                4000, 0, List.of(), Set.of(2L));
        assertThat(result.text()).contains("【已有指标知识】", "历史指标", "【本轮新增指标知识】", "新增指标");
        assertThat(result.text().indexOf("历史指标")).isLessThan(result.text().indexOf("【本轮新增指标知识】"));
    }

    @Test
    void noNewMetricIsInternalStatusRatherThanMandatoryUserWarning() {
        String text = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, Map.of(),
                Set.of(), 1000, List.of("本轮未新增指标知识。")).text();
        assertThat(text).contains("【本轮指标提示】本轮未新增指标知识。");
        assertThat(text).doesNotContain("回答前必须按上述提示处理");
    }

    @Test
    void tableOnlyWithoutCatalogCannotExposeUnverifiedKnowledge() {
        var result = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_ANALYSIS,
                Map.of(1L, metric(1, "测试指标")), Set.of("stock_bill"), Map.of(), 4000, 0,
                List.of(), Set.of(1L), true);
        assertThat(result.text()).contains("无法核实").doesNotContain("confirmed_at", "测试指标");
    }

    private static MetricDefinition metric(long id, String name) {
        return new MetricDefinition(id, name, "业务定义" + id,
                "期间数量 / 平均数量",
                List.of(new MetricDependency("依赖A", List.of("stock_bill"),
                        "按 confirmed_at 汇总 change_qty 并除以100。")),
                List.of("要求一", "要求二"), "次", "warehouse", 1, 2);
    }

    private static Map<String, Set<String>> columns(String... entries) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        for (String entry : entries) {
            String[] parts = entry.split(":");
            result.put(parts[0], Set.of(parts[1].split(",")));
        }
        return result;
    }

    @Test
    void rendersDifferentTemplatesForMainAnalysisAndSql() {
        Map<Long, MetricDefinition> defs = new LinkedHashMap<>();
        defs.put(200L, metric(200, "后一个指标"));
        defs.put(100L, metric(100, "库存周转率"));
        var tables = Set.of("stock_bill", "warehouse_stock");
        var columns = columns("stock_bill:confirmed_at,change_qty", "warehouse_stock:id");
        String main = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, defs, tables, columns,
                4000, List.of()).text();
        String analysis = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_ANALYSIS, defs, tables,
                columns, 4000, List.of()).text();
        String sql = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_SQL, defs, tables, columns,
                4000, List.of()).text();
        // 稳定 ID 顺序，不包含别名/关键词字段
        assertThat(main.indexOf("库存周转率")).isLessThan(main.indexOf("后一个指标"));
        assertThat(main).contains("业务定义100", "单位：次", "公式：期间数量 / 平均数量", "要求一", "要求二",
                "业务依赖：依赖A");
        assertThat(main).doesNotContain("stock_bill", "confirmed_at", "change_qty");
        assertThat(analysis).contains("1) 依赖A", "stock_bill", "confirmed_at", "change_qty", "要求一");
        assertThat(sql).contains("公式：期间数量 / 平均数量", "单位：次", "依赖A", "stock_bill",
                "confirmed_at", "change_qty", "要求一", "要求二");
        assertThat(sql).doesNotContain("业务定义100");
    }

    @Test
    void filtersDependenciesWithRestrictedTables() {
        MetricDefinition def = new MetricDefinition(1L, "跨模块指标", "定义", "公式",
                List.of(new MetricDependency("受限依赖", List.of("sales_order", "secret_table"), "读取未授权表"),
                        new MetricDependency("授权依赖", List.of("stock_bill"), "只读授权表")),
                List.of("要求"), "件", "warehouse", 1, 1);
        Map<Long, MetricDefinition> defs = Map.of(1L, def);
        Map<String, Set<String>> columns = columns("stock_bill:approved_at");
        String sql = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_SQL, defs,
                Set.of("stock_bill"), columns, 4000, List.of()).text();
        assertThat(sql).contains("授权依赖", "stock_bill", "只读授权表");
        assertThat(sql).doesNotContain("受限依赖", "sales_order", "secret_table", "读取未授权表");
    }

    @Test
    void budgetKeepsLastCompleteBlockOnlyWithinConfiguredOverflow() {
        MetricDefinition first = new MetricDefinition(1L, "指标一", "定义一", "公式甲=完整公式A+完整公式B",
                List.of(), List.of("要求甲"), "件", "warehouse", 1, 1);
        Map<Long, MetricDefinition> defs = Map.of(1L, first);
        int fullTokens = TokenEstimator.estimate(MetricKnowledgeRenderer.render(
                MetricKnowledgeRuntime.AGENT_MAIN, defs, Set.of(), Map.of(), 10000, 0, List.of()).text());

        // T == B，完整保留
        var exact = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, defs, Set.of(), Map.of(),
                fullTokens, 0, List.of());
        assertThat(exact.includedIds()).containsExactly(1L);
        assertThat(exact.overflowUsed()).isFalse();
        assertThat(exact.text()).contains("公式甲=完整公式A+完整公式B");

        // B < T <= B+G，最后一个完整块允许超额保留并标记 overflowUsed
        var overflow = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, defs, Set.of(), Map.of(),
                fullTokens - 1, 1, List.of());
        assertThat(overflow.includedIds()).containsExactly(1L);
        assertThat(overflow.overflowUsed()).isTrue();
        assertThat(overflow.tokens()).isEqualTo(fullTokens);

        // T == B+G，边界允许
        var edge = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, defs, Set.of(), Map.of(),
                fullTokens - 2, 2, List.of());
        assertThat(edge.includedIds()).containsExactly(1L);
        assertThat(edge.overflowUsed()).isTrue();

        // T == B+G+1，整块省略且不截断公式
        var rejected = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, defs, Set.of(), Map.of(),
                fullTokens - 3, 2, List.of());
        assertThat(rejected.includedIds()).isEmpty();
        assertThat(rejected.omittedIds()).containsExactly(1L);
        assertThat(rejected.text()).contains("1 条指标因上下文限制未展开").doesNotContain("公式甲=");

        // G = 0 恢复严格边界
        var strict = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, defs, Set.of(), Map.of(),
                fullTokens - 1, 0, List.of());
        assertThat(strict.includedIds()).isEmpty();
        assertThat(strict.omittedIds()).containsExactly(1L);
    }

    @Test
    void noticesAndOmittedHintAreIncludedInFinalBudgetAndCauseRollbackWithinUnifiedLimit() {
        MetricDefinition first = new MetricDefinition(1L, "指标一", "定义一", "公式甲=完整公式A+完整公式B",
                List.of(), List.of("要求甲"), "件", "warehouse", 1, 1);
        MetricDefinition second = new MetricDefinition(2L, "指标二", "定义二", "公式乙=" + "长".repeat(120),
                List.of(), List.of("要求乙"), "件", "warehouse", 1, 1);
        Map<Long, MetricDefinition> defs = new LinkedHashMap<>();
        defs.put(1L, first);
        defs.put(2L, second);
        int singleBase = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN,
                Map.of(1L, first), Set.of(), Map.of(), 10000, 0, List.of("自定义权限限制提示")).tokens();
        int omittedHint = TokenEstimator.estimate("注意：本轮有 1 条指标因上下文限制未展开，不得推测其口径。");
        int budget = singleBase + omittedHint + 5;
        var rendered = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, defs, Set.of(), Map.of(),
                budget, 0, List.of("自定义权限限制提示"));
        assertThat(singleBase).isPositive();
        assertThat(rendered.includedIds()).contains(1L);
        assertThat(rendered.omittedIds()).contains(2L);
        assertThat(rendered.text()).contains("自定义权限限制提示", "1 条指标因上下文限制未展开")
                .doesNotContain("公式乙=");
        assertThat(rendered.tokens()).isEqualTo(TokenEstimator.estimate(rendered.text()));
        assertThat(rendered.overflowUsed()).isEqualTo(rendered.tokens() > budget);
    }

    @Test
    void noticesAndHeaderNeverExceedHardBudget() {
        var rendered = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, Map.of(), Set.of(),
                Map.of(), 20, 0, List.of("超长提示".repeat(100)));
        assertThat(rendered.tokens()).isLessThanOrEqualTo(20);
        assertThat(rendered.tokens()).isEqualTo(TokenEstimator.estimate(rendered.text()));
        assertThat(rendered.includedIds()).isEmpty();
    }

    @Test
    void conflictAndMissingDefinitionNoticesAreRenderedExplicitly() {
        MetricDefinition first = new MetricDefinition(1L, "同名指标", "定义一", "公式甲",
                List.of(), List.of(), "件", "warehouse", 1, 1);
        MetricDefinition second = new MetricDefinition(2L, "同名指标", "定义二", "公式乙",
                List.of(), List.of(), "个", "sales", 1, 1);
        Map<Long, MetricDefinition> defs = new LinkedHashMap<>();
        defs.put(1L, first);
        defs.put(2L, second);

        var rendered = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, defs, Set.of(),
                Map.of(), 4000, 0, List.of("自定义口径提示"));

        assertThat(rendered.text()).contains("同名指标", "多个不同口径定义", "ID：1、2", "澄清",
                "自定义口径提示", "公式甲", "公式乙");
        var noticeOnly = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, Map.of(),
                Set.of(), Map.of(), 4000, 0, List.of("缺少可信定义时说明限制"));
        assertThat(noticeOnly.text()).contains(MetricKnowledgeRenderer.MARKER,
                "缺少可信定义时说明限制");
        assertThat(noticeOnly.includedIds()).isEmpty();
    }

    @Test
    void restrictedFormulaAndCrossTableSameNameColumnCannotLeak() {
        MetricDefinition sales = new MetricDefinition(1008L, "销售额",
                "按审核通过的有效销售订单金额汇总。", "销售额 = Σ sales_order.total_amount（有效状态）",
                List.of(new MetricDependency("有效销售订单金额", List.of("sales_order"),
                        "筛选 deleted=0 且 status=APPROVED，汇总 total_amount 后除以100。")),
                List.of("订单金额单位分，展示前除以100"), "元", "sales", 1, 1);
        var tables = Set.of("sales_order", "purchase_order");
        var restrictedColumns = columns("sales_order:id,order_no", "purchase_order:id,total_amount");
        var fullColumns = columns("sales_order:id,order_no,total_amount,approved_at,status,deleted",
                "purchase_order:id,total_amount");

        for (String role : List.of(MetricKnowledgeRuntime.AGENT_MAIN,
                MetricKnowledgeRuntime.AGENT_ANALYSIS, MetricKnowledgeRuntime.AGENT_SQL)) {
            String restricted = MetricKnowledgeRenderer.render(role, Map.of(1008L, sales), tables,
                    restrictedColumns, 4000, 0, List.of()).text();
            assertThat(restricted).doesNotContain("sales_order.total_amount", "total_amount");
            assertThat(restricted).contains("销售额", "当前权限不支持");
            if (!MetricKnowledgeRuntime.AGENT_SQL.equals(role)) {
                assertThat(restricted).contains("按审核通过的有效销售订单金额汇总");
            }
            var rendered = MetricKnowledgeRenderer.render(role, Map.of(1008L, sales), tables,
                    restrictedColumns, 4000, 0, List.of());
            assertThat(rendered.restrictedIds()).containsExactly(1008L);
        }
        String full = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_SQL, Map.of(1008L, sales),
                tables, fullColumns, 4000, 0, List.of()).text();
        assertThat(full).contains("sales_order.total_amount", "有效销售订单金额", "total_amount");
    }

    @Test
    void bareColumnsAreAttributedOnlyWhenUniqueAndNoTableDependencyStaysUsable() {
        MetricDefinition amount = new MetricDefinition(1005L, "库存金额", "资金占用",
                "库存金额 = Σ (库存数量 × 参考采购价) ÷ 10000（元）",
                List.of(new MetricDependency("库存数量与参考采购价", List.of("warehouse_stock", "product"),
                        "warehouse_stock.stock_qty 与 product.reference_purchase_price，按 product_id 关联")),
                List.of("库存数量和参考价分别已乘100和按分存储，乘积除以10000换算成元"), "元", "warehouse", 1, 1);
        MetricDefinition slow = new MetricDefinition(1006L, "滞销", "无销售出库且有库存", "滞销判定 = 出库量为0",
                List.of(new MetricDependency("销售出库量", List.of("stock_bill", "stock_bill_item"),
                                "只统计 bill_type = SALES_OUT，按 confirmed_at 归期，change_qty 取反除以100"),
                        new MetricDependency("当前账面库存", List.of("warehouse_stock", "warehouse", "product"),
                                "仓库需 status=1 且 deleted=0，产品需 status=1 且 deleted=0")),
                List.of("默认窗口90天"), "状态", "warehouse", 1, 1);
        MetricDefinition netGap = new MetricDefinition(1037L, "净缺口", "短缺量",
                "最大值（0，新增需求 − 可用库存）",
                List.of(new MetricDependency("窗口新增需求", List.of(),
                        "使用用户明确提供或已确认的同仓同商品预测需求。")),
                List.of("按商品和计量单位分别统计"), "件", "warehouse", 1, 1);
        Map<Long, MetricDefinition> defs = new LinkedHashMap<>();
        defs.put(1005L, amount);
        defs.put(1006L, slow);
        defs.put(1037L, netGap);
        var tables = Set.of("warehouse_stock", "product", "stock_bill", "stock_bill_item", "warehouse");
        var cols = columns(
                "warehouse_stock:warehouse_id,product_id,unit_name,stock_qty,locked_qty",
                "product:id,reference_purchase_price,status,deleted",
                "stock_bill:bill_type,confirmed_at",
                "stock_bill_item:change_qty",
                "warehouse:status,deleted");

        var rendered = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_ANALYSIS, defs, tables,
                cols, 10000, 0, List.of());
        assertThat(rendered.includedIds()).containsExactly(1005L, 1006L, 1037L);
        assertThat(rendered.text()).contains("warehouse_stock.stock_qty", "reference_purchase_price",
                "product_id", "bill_type", "change_qty", "SALES_OUT", "窗口新增需求", "预测需求");
        // 1006 的当前账面库存依赖含多表歧义裸列 status/deleted，整条不确定说明省略并记录受限。
        assertThat(rendered.text()).doesNotContain("当前账面库存", "仓库需 status=1");
        assertThat(rendered.restrictedIds()).containsExactly(1006L);
    }

    @Test
    void emptyOrNullSchemaNeverLeaksDependenciesOrFormulas() {
        MetricDefinition def = new MetricDefinition(1L, "受限指标", "业务定义", "指标 = sales_order.total_amount",
                List.of(new MetricDependency("授权依赖", List.of("stock_bill"),
                        "按 confirmed_at 汇总 change_qty")),
                List.of("要求"), "件", "warehouse", 1, 1);
        String main = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, Map.of(1L, def),
                null, null, 4000, 0, List.of()).text();
        assertThat(main).doesNotContain("sales_order.total_amount", "stock_bill", "confirmed_at",
                "change_qty");
        assertThat(main).contains("受限指标", "业务定义", "当前权限不支持");
        String sql = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_SQL, Map.of(1L, def),
                null, null, 4000, 0, List.of()).text();
        assertThat(sql).doesNotContain("sales_order.total_amount", "stock_bill", "confirmed_at",
                "change_qty", "授权依赖");
        assertThat(sql).contains("受限指标", "当前权限不支持");
    }

    @Test
    void emptyDefinitionsAndUnknownAgentTypeAreHandledSafely() {
        var empty = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_SQL, Map.of(),
                Set.of(), 4000);
        assertThat(empty.text()).isEmpty();
        assertThat(empty.tokens()).isZero();
        assertThat(empty.includedIds()).isEmpty();
        assertThat(empty.omittedIds()).isEmpty();

        Map<Long, MetricDefinition> defs = Map.of(1L, metric(1, "库存周转率"));
        String unknown = MetricKnowledgeRenderer.render("unknown", defs, Set.of(), 4000).text();
        String main = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, defs,
                Set.of(), 4000).text();
        assertThat(unknown).isEqualTo(main);
        String caseInsensitive = MetricKnowledgeRenderer.render(" sql ", defs,
                Set.of("stock_bill"), 4000).text();
        assertThat(caseInsensitive).contains("以下为本次取数涉及的指标口径与依赖获取说明");
    }
}
