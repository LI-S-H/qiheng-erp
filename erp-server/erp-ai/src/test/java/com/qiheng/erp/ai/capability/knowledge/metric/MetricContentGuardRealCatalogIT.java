package com.qiheng.erp.ai.capability.knowledge.metric;



import com.qiheng.erp.ai.agent.knowledge.renderer.MetricKnowledgeRenderer;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** 使用开发库 55 条真实指标验证三角色授权内容过滤（只读指标表，不修改索引或指标）。 */
@EnabledIfEnvironmentVariable(named = "ERP_METRIC_IT", matches = "true")
class MetricContentGuardRealCatalogIT {

    @Test
    void realCatalogFullAndRestrictedRoleViews() throws Exception {
        MetricIntegrationSupport support = new MetricIntegrationSupport("ai_metric_v13_guard_unused",
                System.getenv().getOrDefault("ERP_SEARCH_ES_URL", "http://127.0.0.1:9200"));
        try {
            List<MetricDefinition> definitions = support.mapper.selectAllNotDeleted().stream()
                    .map(AiMetricConverter::definition).toList();
            assertThat(definitions).hasSize(55);
            assertThat(definitions.stream().filter(d -> d.status() == 1).count()).isEqualTo(54);
            Map<Long, MetricDefinition> map = new LinkedHashMap<>();
            for (MetricDefinition definition : definitions) {
                map.put(definition.id(), definition);
            }
            AuthorizedSchemaSnapshot full = fullSnapshot(support);
            var main = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_MAIN, map,
                    full.tableNames(), columnsOf(full), 12000, 256, List.of());
            var analysis = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_ANALYSIS, map,
                    full.tableNames(), columnsOf(full), 12000, 256, List.of());
            var sql = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_SQL, map,
                    full.tableNames(), columnsOf(full), 12000, 256, List.of());
            assertThat(main.text()).contains("库存金额", "库存周转天数", "净缺口", "窗口新增需求",
                    "业务依赖：库存数量与参考采购价");
            assertThat(main.text()).doesNotContain("warehouse_stock", "stock_bill", "sales_order",
                    "purchase_order", "outbound_bill", "confirmed_at", "approved_at", "create_time",
                    "current_qty", "inbound_qty", "total_amount", "stock_qty");
            assertThat(analysis.text()).contains("warehouse_stock.stock_qty", "reference_purchase_price",
                    "product_id", "SALES_OUT", "窗口新增需求");
            assertThat(sql.text()).contains("sales_order.total_amount", "库存金额", "要求：")
                    .doesNotContain("业务定义");
            assertThat(sql.text()).contains("近90天销售出库量等于0时返回空并标注无近期销售");

            // A03：1006 多表歧义裸列整条省略、1012 非声明表/未知字段要求省略、1037 无表纯业务依赖保留。
            assertThat(analysis.restrictedIds()).contains(1006L, 1012L);
            assertThat(sql.restrictedIds()).contains(1006L, 1012L);
            assertThat(analysis.text()).contains("窗口新增需求")
                    .doesNotContain("仓库需 status=1");

            // A02：销售订单金额列受限，采购表同名列可见也不能放行销售金额公式。
            Map<String, Set<String>> restrictedColumns = new LinkedHashMap<>();
            restrictedColumns.put("sales_order", Set.of("id", "order_no"));
            restrictedColumns.put("purchase_order", Set.of("id", "total_amount"));
            Set<String> restrictedTables = Set.of("sales_order", "purchase_order");
            Map<Long, MetricDefinition> salesAndPurchase = new LinkedHashMap<>();
            salesAndPurchase.put(1008L, map.get(1008L));
            salesAndPurchase.put(1011L, map.get(1011L));
            for (String role : List.of(MetricKnowledgeRuntime.AGENT_MAIN,
                    MetricKnowledgeRuntime.AGENT_ANALYSIS, MetricKnowledgeRuntime.AGENT_SQL)) {
                var restricted = MetricKnowledgeRenderer.render(role, salesAndPurchase, restrictedTables,
                        restrictedColumns, 4000, 0, List.of());
                assertThat(restricted.restrictedIds()).containsExactlyInAnyOrder(1008L, 1011L);
                assertThat(restricted.text()).contains("销售额", "采购成交额", "当前权限不支持")
                        .doesNotContain("1008 的");
                // 1008 的受限公式不泄露；1011 的采购表同名列仅分析与 SQL 视图可见。
                if (MetricKnowledgeRuntime.AGENT_MAIN.equals(role)) {
                    assertThat(restricted.text()).doesNotContain("purchase_order.total_amount",
                            "sales_order.total_amount", "total_amount");
                } else {
                    assertThat(restricted.text()).contains("purchase_order.total_amount");
                    assertThat(restricted.text().replace("purchase_order.total_amount", ""))
                            .doesNotContain("sales_order.total_amount", "total_amount");
                }
            }
            String fullSql = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_SQL,
                    Map.of(1008L, map.get(1008L), 1011L, map.get(1011L)),
                    full.tableNames(), columnsOf(full), 4000, 0, List.of()).text();
            assertThat(fullSql).contains("sales_order.total_amount", "purchase_order.total_amount");

            writeEvidence(main, analysis, sql, full);
        } finally {
            support.close();
        }
    }

    private AuthorizedSchemaSnapshot fullSnapshot(MetricIntegrationSupport support) throws Exception {
        List<AuthorizedSchemaSnapshot.Table> tables = new ArrayList<>();
        Map<String, List<AuthorizedSchemaSnapshot.Column>> columns = new LinkedHashMap<>();
        try (Connection connection = support.dataSource.getConnection()) {
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT table_name, business_name, module_code FROM ai_data_table WHERE deleted=0 AND status=1 ORDER BY sort_order");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String table = rs.getString(1);
                    tables.add(new AuthorizedSchemaSnapshot.Table(table, rs.getString(2), rs.getString(3),
                            false, "id"));
                    columns.put(table, new ArrayList<>());
                }
            }
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT table_name, column_name FROM ai_data_table_column WHERE deleted=0 AND status=1");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    List<AuthorizedSchemaSnapshot.Column> list = columns.get(rs.getString(1));
                    if (list != null) {
                        list.add(new AuthorizedSchemaSnapshot.Column(rs.getString(2), true, false));
                    }
                }
            }
        }
        return AuthorizedSchemaSnapshot.of("", tables, columns);
    }

    private static Map<String, Set<String>> columnsOf(AuthorizedSchemaSnapshot snapshot) {
        Map<String, Set<String>> result = new LinkedHashMap<>();
        for (String table : snapshot.tableNames()) {
            result.put(table, Set.copyOf(snapshot.columnNames(table)));
        }
        return result;
    }

    private void writeEvidence(MetricKnowledgeRenderer.Rendered main, MetricKnowledgeRenderer.Rendered analysis,
                               MetricKnowledgeRenderer.Rendered sql, AuthorizedSchemaSnapshot full) throws Exception {
        Path dir = evidenceDir();
        Files.createDirectories(dir);
        Map<String, Object> data = new LinkedHashMap<>();
        data.put("catalogTables", full.tableNames().size());
        data.put("mainRestrictedIds", main.restrictedIds());
        data.put("analysisRestrictedIds", analysis.restrictedIds());
        data.put("sqlRestrictedIds", sql.restrictedIds());
        data.put("mainTokens", main.tokens());
        data.put("analysisTokens", analysis.tokens());
        data.put("sqlTokens", sql.tokens());
        Files.writeString(dir.resolve("content-guard-real-catalog.json"),
                new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT).writeValueAsString(data));
        Files.writeString(dir.resolve("main-rendered-full-access.txt"), main.text());
        Files.writeString(dir.resolve("analysis-rendered-full-access.txt"), analysis.text());
        Files.writeString(dir.resolve("sql-rendered-full-access.txt"), sql.text());
    }

    private Path evidenceDir() {
        String configured = System.getenv().getOrDefault("ERP_METRIC_V13_EVIDENCE_DIR",
                "docs/testing/evidence/2026-12-28-erp-search-metric-v1.3");
        Path path = Path.of(configured);
        if (path.isAbsolute()) {
            return path;
        }
        Path current = Path.of("").toAbsolutePath();
        while (current != null && !Files.exists(current.resolve("docs"))) {
            current = current.getParent();
        }
        return current == null ? path : current.resolve(path);
    }
}
