package com.qiheng.erp.ai.capability.knowledge.metric;



import com.qiheng.erp.ai.agent.knowledge.renderer.MetricKnowledgeRenderer;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** 只读验证开发目录的表级授权与替代数据路径。 */
@EnabledIfEnvironmentVariable(named = "ERP_METRIC_V14_READ_ONLY", matches = "true")
class MetricTableAccessReadOnlyIT {
    @Test
    void registeredCatalogAndAlternativePathsAreUsable() throws Exception {
        var support = new MetricIntegrationSupport("ai_metric", "http://127.0.0.1:9200");
        try {
            var snapshot = MetricEvaluationV14ReadOnlyIT.fullSchema(support);
            Map<Long, MetricDefinition> definitions = new LinkedHashMap<>();
            support.mapper.selectAllNotDeleted().stream().map(AiMetricConverter::definition)
                    .forEach(definition -> definitions.put(definition.id(), definition));
            assertThat(definitions).hasSize(55);
            for (var definition : definitions.values()) {
                for (var dependency : definition.dependencies()) {
                    assertThat(snapshot.tableNames()).containsAll(dependency.tables());
                    for (String table : snapshot.tableNames()) {
                        Pattern mention = Pattern.compile("(?i)(?<![a-z0-9_])" + Pattern.quote(table)
                                + "(?![a-z0-9_])");
                        if (mention.matcher(dependency.acquisition()).find()) {
                            assertThat(dependency.tables()).as("指标 %s 依赖 %s 的表归属", definition.id(),
                                    dependency.name()).contains(table);
                        }
                    }
                    if (dependency.tables().isEmpty()) {
                        assertThat(definition.id()).isEqualTo(1037L);
                        assertThat(dependency.name()).isEqualTo("窗口新增需求");
                    }
                }
            }
            var columns = new LinkedHashMap<String, Set<String>>();
            for (String table : snapshot.tableNames()) {
                columns.put(table, Set.copyOf(snapshot.columnNames(table)));
            }
            for (long id : List.of(1006L, 1012L, 1013L)) {
                var rendered = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_ANALYSIS,
                        Map.of(id, definitions.get(id)), snapshot.tableNames(), columns, 4000, 0,
                        List.of(), Set.of(id), true, snapshot.tableNames(), snapshot.allColumnNames());
                assertThat(rendered.restrictedIds()).as("全权限指标 %s", id).isEmpty();
            }
            for (var definition : definitions.values()) {
                if (definition.status() != 1) {
                    continue;
                }
                for (String role : List.of(MetricKnowledgeRuntime.AGENT_MAIN, MetricKnowledgeRuntime.AGENT_ANALYSIS,
                        MetricKnowledgeRuntime.AGENT_SQL)) {
                    var rendered = MetricKnowledgeRenderer.render(role, Map.of(definition.id(), definition),
                            snapshot.tableNames(), columns, 4000, 0, List.of(), Set.of(definition.id()), true,
                            snapshot.tableNames(), snapshot.allColumnNames());
                    assertThat(rendered.restrictedIds()).as("全权限指标 %s 角色 %s", definition.id(), role).isEmpty();
                }
            }
            var limited = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_ANALYSIS,
                    Map.of(1037L, definitions.get(1037L)),
                    Set.of("warehouse_stock", "purchase_order", "purchase_order_item"), columns,
                    4000, 0, List.of(), Set.of(1037L), true, snapshot.tableNames(), snapshot.allColumnNames());
            assertThat(limited.text()).contains("窗口新增需求", "用户明确提供", "当前可用库存", "可信在途供应")
                    .doesNotContain("sales_order.id", "不能据此计算");
            assertThat(limited.restrictedIds()).containsExactly(1037L);
            var salesOnly = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_SQL,
                    Map.of(1006L, definitions.get(1006L), 1008L, definitions.get(1008L),
                            1012L, definitions.get(1012L)), Set.of("sales_order"), columns,
                    4000, 0, List.of(), Set.of(1006L, 1008L, 1012L), true,
                    snapshot.tableNames(), snapshot.allColumnNames());
            assertThat(salesOnly.text()).contains("total_amount")
                    .doesNotContain("warehouse_stock.stock_qty", "purchase_order_item.purchase_order_id");
            assertThat(salesOnly.restrictedIds()).contains(1006L, 1012L).doesNotContain(1008L);
            var purchaseOnly = MetricKnowledgeRenderer.render(MetricKnowledgeRuntime.AGENT_SQL,
                    Map.of(1012L, definitions.get(1012L)), Set.of("purchase_order", "purchase_order_item"),
                    columns, 4000, 0, List.of(), Set.of(1012L), true,
                    snapshot.tableNames(), snapshot.allColumnNames());
            assertThat(purchaseOnly.restrictedIds()).isEmpty();
            assertThat(purchaseOnly.text()).contains("purchase_order_item.purchase_order_id")
                    .doesNotContain("warehouse_stock");
        } finally {
            // support.close() 会清理测试别名，不可对真实 ai_metric 别名使用。
            support.transport.close();
            support.restClient.close();
        }
    }
}
