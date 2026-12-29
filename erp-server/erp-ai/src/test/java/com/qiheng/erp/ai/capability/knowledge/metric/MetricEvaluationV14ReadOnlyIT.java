package com.qiheng.erp.ai.capability.knowledge.metric;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.qiheng.erp.ai.capability.sql.SchemaProvider;
import com.qiheng.erp.ai.infrastructure.config.properties.AiMetricProperties;
import com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot;
import com.qiheng.erp.search.rerank.OllamaRerankService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

/** 只读访问开发指标目录与现有 ES 别名，记录融合评分的真实输入及轨迹。 */
@EnabledIfEnvironmentVariable(named = "ERP_METRIC_V14_READ_ONLY", matches = "true")
class MetricEvaluationV14ReadOnlyIT {
    @Test
    void recordsRealRoutesAndScoring() throws Exception {
        var mapper = new ObjectMapper();
        var support = new MetricIntegrationSupport("ai_metric", "http://127.0.0.1:9200");
        var properties = new AiMetricProperties(true, "ai_metric", 10, 5f, 4f, 3f, 1f,
                0.70, 2, 20, 12000, 30, 3, true, 256, 5000,
                new AiMetricProperties.Extractor("http://127.0.0.1:11434", "qwen3.5:2b", 15000, 4, 32),
                new AiMetricProperties.Fusion(true, 5, 0.5, 0.3, 0.2,
                        Double.parseDouble(System.getenv().getOrDefault("ERP_METRIC_V14_RETRIEVAL_WEIGHT", "0.6")),
                        Double.parseDouble(System.getenv().getOrDefault("ERP_METRIC_V14_FUSION_THRESHOLD", "0.5"))),
                Boolean.parseBoolean(System.getenv().getOrDefault("ERP_METRIC_V14_TABLE_ONLY", "false")));
        try {
            var snapshot = fullSchema(support);
            SchemaProvider schema = permissions -> {
                var active = snapshot;
                if (Boolean.parseBoolean(System.getenv().getOrDefault("ERP_METRIC_V14_REAL_SCHEMA", "false"))) {
                    try {
                        active = fullSchema(support);
                    } catch (Exception error) {
                        throw new IllegalStateException("读取测试 Schema 失败", error);
                    }
                }
                if (permissions.contains("*")) {
                    return active;
                }
                var tables = active.tables().stream()
                        .filter(table -> "sales".equals(table.moduleCode())).toList();
                var columns = new LinkedHashMap<String, List<AuthorizedSchemaSnapshot.Column>>();
                for (var table : tables) {
                    columns.put(table.name(), active.columns().getOrDefault(table.name(), List.of()));
                }
                return AuthorizedSchemaSnapshot.of("", tables, columns);
            };
            var extractor = new OllamaMetricExtractor(properties, mapper);
            var scorer = new OllamaRerankService("http://127.0.0.1:11434", "qwen3.5:2b", 5000,
                    MetricRerankPrompt.EXPERIMENTAL_SYSTEM_PROMPT, mapper, true);
            extractor.extract("你好", "", List.of("库存金额"), Duration.ofSeconds(60));
            try (var service = new MetricKnowledgeService(properties, support.search, scorer,
                    support.mapper, extractor, schema, mapper)) {
                List<Map<String, Object>> records = new ArrayList<>();
                List<String> questions = List.of("统计今年已审核有效销售订单的销售额。",
                        "最近哪些商品卖得慢，还占用大量库存资金？", "哪些货已经超过90天没有销售出库，还压在仓库里？",
                        "按现在的卖货速度，仓库里的库存大概还要多少天才能卖完？", "客户信用额度是多少？",
                        "供应商综合分怎么计算？", "平均到货周期怎么算？", "今年审核通过的有效采购订单金额合计是多少？",
                        "已审核但还没全部入库的采购订单还有多少数量没有到货？", "销售订单按期出库的比例怎么算？",
                        "当前可用库存低于安全库存时，缺口应该怎么计算？", "工作台按两倍安全库存给的建议补货量怎么算？",
                        "商品账面库存减去锁定库存后还能卖的数量叫什么？", "呆滞库存占用了多少资金？",
                        "统计去年已确认销售出库数量", "安全线覆盖率怎么计算？", "销售退货申请量是多少？",
                        "创建一张采购订单", "你好，请问你能帮我做什么？", "本月有效销售订单一共有多少笔？",
                        "产品参考销售价是多少？", "供应商质量分是多少？", "已整单收齐但晚于承诺日到货的采购订单数量是多少？",
                        "供应商对这个产品的最低订购量是多少？", "按供应商和产品查询最近一次采购成交价",
                        "当前有效的采购报价怎么查？", "采购订单已经实际入库的商品数量合计是多少？",
                        "产品的安全库存阈值是多少？", "上个月销售退货单已经批准的数量是多少？", "供应商综合分是多少？");
                if ("true".equalsIgnoreCase(System.getenv("ERP_METRIC_V14_HOLDOUT"))) {
                    questions = List.of("仓库里已经预占的库存数量是多少？", "当前账面结存了多少商品？",
                            "今年审核有效的采购单总共有多少笔？", "已执行的采购退货数量是多少？",
                            "向供应商提出的退货申请数量是多少？", "销售退货申请占同期销售出库的比例是多少？",
                            "按采购数量加权计算平均采购单价", "当前超期还没有发出的销售订单数量有多少？",
                            "产品档案中的参考采购价是多少？", "目前启用的供应商一共有几家？",
                            "未来十五天需求减去可用库存和可信到货量还有多少净缺口？",
                            "帮我修改一张销售订单", "谢谢，再见", "打开采购订单明细页面");
                } else if ("2".equals(System.getenv("ERP_METRIC_V14_HOLDOUT"))) {
                    questions = List.of("向供应商退货的申请数量是多少？", "上个月客户要求退回商品多少件？",
                            "已确认销售出库商品多少？", "采购订单实际入库了多少商品？",
                            "超期还未到货的采购订单有几笔？", "查询供应商综合评分",
                            "新增一笔销售订单", "帮我取消采购单", "估算当前库存占用多少资金？",
                            "商品安全库存相差多少？");
                } else if ("3".equals(System.getenv("ERP_METRIC_V14_HOLDOUT"))) {
                    questions = List.of("呆滞库存占用了多少资金？", "采购在途数量是多少？", "销售额是多少？",
                            "创建一张采购订单", "供应商综合分是多少？");
                }
                for (String question : questions) {
                    List<String> permissions = "供应商综合分是多少？".equals(question)
                            ? List.of("sales:query") : List.of("*");
                    var result = service.prepareTurn(1L, 1L, permissions, question, List.of(), null);
                    assertThat(result.trace()).isNotNull();
                    Map<String, Object> record = new LinkedHashMap<>();
                    record.put("question", question);
                    record.put("permissions", permissions);
                    record.put("trace", result.trace());
                    record.put("selectedIds", result.metricContext().keySet());
                    record.put("notices", MetricKnowledgeRuntime.from(result).notices());
                    record.put("restrictedIds", MetricKnowledgeRuntime.from(result).rendered().restrictedIds());
                    records.add(record);
                }
                Path target = Path.of(System.getenv().getOrDefault("ERP_METRIC_V14_REPORT", "metric-v14-readonly.json"));
                Files.writeString(target, mapper.enable(SerializationFeature.INDENT_OUTPUT).writeValueAsString(records));
            }
        } finally {
            // 禁止调用 support.close()，它会清理传入的别名及物理索引。
            support.transport.close();
            support.restClient.close();
        }
    }

    static AuthorizedSchemaSnapshot fullSchema(MetricIntegrationSupport support) throws Exception {
        List<AuthorizedSchemaSnapshot.Table> tables = new ArrayList<>();
        Map<String, List<AuthorizedSchemaSnapshot.Column>> columns = new LinkedHashMap<>();
        try (Connection connection = support.dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT t.table_name,t.module_code,c.column_name FROM ai_data_table t "
                             + "JOIN ai_data_table_column c ON c.table_name=t.table_name "
                             + "WHERE t.deleted=0 AND t.status=1 AND c.deleted=0 AND c.status=1")) {
            try (ResultSet result = statement.executeQuery()) {
                while (result.next()) {
                    String table = result.getString(1);
                    if (!columns.containsKey(table)) {
                        columns.put(table, new ArrayList<>());
                        tables.add(new AuthorizedSchemaSnapshot.Table(table, table, result.getString(2), false, "id"));
                    }
                    columns.get(table).add(new AuthorizedSchemaSnapshot.Column(result.getString(3), true, false));
                }
            }
        }
        return AuthorizedSchemaSnapshot.of("", tables, columns);
    }
}
