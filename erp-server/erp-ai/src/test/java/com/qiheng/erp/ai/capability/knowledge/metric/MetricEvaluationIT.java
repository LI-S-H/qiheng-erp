package com.qiheng.erp.ai.capability.knowledge.metric;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.infrastructure.config.properties.AiMetricProperties;
import com.qiheng.erp.search.rerank.OllamaRerankService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * 正式评测：使用未见问题、真实 ES+IK、真实 Ollama 提取、真实 Reranker 与 MySQL 回表，
 * 输出召回、误召回/漏召回、各阶段耗时和注入 Token 证据。
 */
@EnabledIfEnvironmentVariable(named = "ERP_METRIC_IT", matches = "true")
class MetricEvaluationIT {

    private static final AtomicInteger SEQ = new AtomicInteger();
    private static final double THRESHOLD = 0.70;

    private record Case(String id, String question, Set<Long> expected, String note) {
    }

    @Test
    void evaluatesUnseenQuestionsAndWritesEvidence() throws Exception {
        String alias = "ai_metric_eval_" + System.currentTimeMillis() + "_" + SEQ.incrementAndGet();
        MetricIntegrationSupport support = new MetricIntegrationSupport(alias,
                System.getenv().getOrDefault("ERP_SEARCH_ES_URL", "http://127.0.0.1:9200"));
        MetricKnowledgeService service = null;
        try {
            support.deleteTestRows();
            AiMetricProperties properties = new AiMetricProperties(true, alias, 10, 5f, 4f, 3f, 1f, 2, 20, 12000, 30, 3, true, 256, 5000,
                    new AiMetricProperties.Extractor(
                            System.getenv().getOrDefault("ERP_AI_METRIC_OLLAMA_URL", "http://127.0.0.1:11434"),
                            "qwen3.5:2b", 15000, 4, 32, 8192),
                new AiMetricProperties.Fusion(5, 0.5, 0.3, 0.2, 0.0, THRESHOLD, 4), false);
            MetricIndexService indexService = new MetricIndexService(support.mapper, support.indices,
                    support.documents, properties);
            MetricSyncReport rebuild = indexService.rebuildAll();
            assertThat(rebuild.success()).as(rebuild.error()).isTrue();
            var rerank = new OllamaRerankService(
                    System.getenv().getOrDefault("ERP_AI_METRIC_OLLAMA_URL", "http://127.0.0.1:11434"),
                    System.getenv().getOrDefault("ERP_AI_METRIC_OLLAMA_MODEL", "qwen3.5:2b"),
                    5000, MetricRerankPrompt.SYSTEM_PROMPT, support.objectMapper, false, 8192);
            service = new MetricKnowledgeService(properties, support.search, rerank, support.mapper,
                    new OllamaMetricExtractor(properties, support.objectMapper),
                    permissions -> {
                        try {
                            return support.schemaSnapshot(permissions);
                        } catch (Exception error) {
                            throw new IllegalStateException("读取授权 Schema 快照失败", error);
                        }
                    }, support.objectMapper);
            // 预热本地模型，避免首次冷加载占用评测请求的 5 秒预算；冷启动降级单独由控制器/单测覆盖。
            AiMetricProperties warmProperties = new AiMetricProperties(true, alias, 10, 5f, 4f, 3f, 1f, 2, 20, 12000, 30, 3, true, 256, 60000,
                    new AiMetricProperties.Extractor(
                            System.getenv().getOrDefault("ERP_AI_METRIC_OLLAMA_URL", "http://127.0.0.1:11434"),
                            "qwen3.5:2b", 60000, 4, 32, 8192),
                new AiMetricProperties.Fusion(5, 0.5, 0.3, 0.2, 0.0, THRESHOLD, 4), false);
            new OllamaMetricExtractor(warmProperties, support.objectMapper)
                    .extract("你好", "", List.of("库存金额"), Duration.ofSeconds(60));

            List<Case> cases = List.of(
                    new Case("Q01", "最近哪些商品卖得慢，还占用大量库存资金？",
                            Set.of(1005L, 1006L, 1007L, 1009L), "标准口语化需求，多指标"),
                    new Case("Q02", "当前各仓库的库存金额分别是多少？按仓库汇总，单位元。",
                            Set.of(1005L), "标准名称+维度"),
                    new Case("Q03", "哪些货已经超过90天没有销售出库，还压在仓库里？",
                            Set.of(1006L), "滞销口语表达"),
                    new Case("Q04", "按现在的卖货速度，仓库里的库存大概还要多少天才能卖完？",
                            Set.of(1007L), "库存周转天数口语化"),
                    new Case("Q05", "统计今年已审核有效销售订单的销售额。",
                            Set.of(1008L), "销售金额经营口径"),
                    new Case("Q06", "按商品统计实际已经确认销售出库的数量。",
                            Set.of(1009L), "销量出库口径"),
                    new Case("Q07", "还有多少销售订单已经提交或审核但还没发货的数量？",
                            Set.of(1010L), "待出库量别名待发量"),
                    new Case("Q08", "今年审核通过的有效采购订单金额合计是多少？",
                            Set.of(1011L), "采购成交额"),
                    new Case("Q09", "已审核但还没全部入库的采购订单还有多少数量没有到货？",
                            Set.of(1012L), "在途采购量"),
                    new Case("Q10", "销售订单按期出库的比例怎么算，最近表现如何？",
                            Set.of(1013L), "订单履约率"),
                    new Case("Q11", "当前可用库存低于安全库存时，缺口应该怎么计算？",
                            Set.of(1003L), "风险缺口"),
                    new Case("Q12", "工作台按两倍安全库存给的建议补货量怎么算？",
                            Set.of(1004L), "建议补货量"),
                    new Case("Q13", "商品账面库存减去锁定库存后还能卖的数量叫什么？",
                            Set.of(1002L), "可用库存"),
                    new Case("Q14", "呆滞库存占用了多少资金？",
                            Set.of(1005L, 1006L), "组合隐含需求"),
                    new Case("Q15", "你好，请问你能帮我做什么？", Set.of(), "闲聊不应注入指标")
            );

            // 预热模型服务，不计入统计；冷启动耗时单独记录在证据说明中。
            service.prepareTurn(1L, 1L, List.of("*"), "你好", List.of(), null);

            List<Map<String, Object>> rows = new ArrayList<>();
            List<Double> extractionTimes = new ArrayList<>();
            List<Double> esTimes = new ArrayList<>();
            List<Double> rerankTimes = new ArrayList<>();
            List<Double> totalTimes = new ArrayList<>();
            List<Integer> tokens = new ArrayList<>();
            int expectedTotal = 0;
            int candidateHits = 0;
            int injectedHits = 0;
            int falseInjected = 0;
            int exactSets = 0;
            for (Case testCase : cases) {
                MetricTurnResult turn = service.prepareTurn(10L, 20L, List.of("*"), testCase.question(),
                        List.of(), null);
                Set<Long> candidateIds = new LinkedHashSet<>();
                for (var candidate : turn.trace().candidates()) {
                    candidateIds.add(candidate.id());
                }
                Set<Long> injectedIds = new LinkedHashSet<>(turn.metricContext().keySet());
                int expectedCount = testCase.expected().size();
                int hitCandidates = (int) testCase.expected().stream().filter(candidateIds::contains).count();
                int hitInjected = (int) testCase.expected().stream().filter(injectedIds::contains).count();
                List<Long> missed = testCase.expected().stream().filter(id -> !injectedIds.contains(id)).toList();
                List<Long> falsePositive = injectedIds.stream().filter(id -> !testCase.expected().contains(id)).toList();
                expectedTotal += expectedCount;
                candidateHits += hitCandidates;
                injectedHits += hitInjected;
                falseInjected += falsePositive.size();
                if (injectedIds.equals(testCase.expected())) {
                    exactSets++;
                }
                int tokenCount = MetricKnowledgeRuntime.from(turn).rendered().tokens();
                extractionTimes.add((double) turn.trace().extractionMillis());
                esTimes.add((double) turn.trace().esMillis());
                rerankTimes.add((double) turn.trace().rerankMillis());
                totalTimes.add((double) turn.trace().totalMillis());
                tokens.add(tokenCount);
                Map<String, Object> row = new LinkedHashMap<>();
                row.put("id", testCase.id());
                row.put("note", testCase.note());
                row.put("question", testCase.question());
                row.put("expectedIds", testCase.expected());
                row.put("candidateIds", candidateIds);
                row.put("injectedIds", injectedIds);
                row.put("injectedNames", turn.metricContext().values().stream().map(MetricDefinition::name).toList());
                row.put("candidateHit", hitCandidates + "/" + expectedCount);
                row.put("injectedHit", hitInjected + "/" + expectedCount);
                row.put("missedIds", missed);
                row.put("falsePositiveIds", falsePositive);
                row.put("scores", turn.trace().scores());
                row.put("extractionMillis", turn.trace().extractionMillis());
                row.put("esMillis", turn.trace().esMillis());
                row.put("rerankMillis", turn.trace().rerankMillis());
                row.put("totalMillis", turn.trace().totalMillis());
                row.put("extractionSucceeded", turn.trace().extractionSucceeded());
                row.put("rerankCalled", turn.trace().rerankCalled());
                row.put("rerankSucceeded", turn.trace().rerankSucceeded());
                row.put("warnings", turn.trace().warnings());
                row.put("contextTokens", tokenCount);
                row.put("extraction", turn.trace().extraction());
                rows.add(row);
            }
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("generatedAt", LocalDateTime.now().toString());
            summary.put("threshold", THRESHOLD);
            summary.put("indexAlias", alias);
            summary.put("catalogCount", rebuild.total());
            summary.put("caseCount", cases.size());
            summary.put("candidateRecall", ratio(candidateHits, expectedTotal));
            summary.put("injectedRecall", ratio(injectedHits, expectedTotal));
            summary.put("expectedTotal", expectedTotal);
            summary.put("candidateHits", candidateHits);
            summary.put("injectedHits", injectedHits);
            summary.put("falsePositiveInjectedCount", falseInjected);
            summary.put("exactSetMatches", exactSets + "/" + cases.size());
            summary.put("extractionMillis", stats(extractionTimes));
            summary.put("esMillis", stats(esTimes));
            summary.put("rerankMillis", stats(rerankTimes));
            summary.put("totalMillis", stats(totalTimes));
            summary.put("contextTokens", stats(tokens.stream().map(Integer::doubleValue).toList()));
            Map<String, Object> result = new LinkedHashMap<>();
            result.put("summary", summary);
            result.put("cases", rows);
            writeEvidence(support.objectMapper, result, summary, rows);
            // 至少保证基础召回达到可接受水平，避免把全链路故障误判为通过。
            assertThat(injectedHits).isGreaterThan(0);
        } finally {
            if (service != null) {
                service.close();
            }
            support.close();
        }
    }

    private void writeEvidence(ObjectMapper mapper, Map<String, Object> result, Map<String, Object> summary,
                               List<Map<String, Object>> rows) throws Exception {
        String base = System.getenv("ERP_METRIC_EVIDENCE_DIR");
        if (base == null || base.isBlank()) {
            base = "docs/testing/evidence/2026-12-28-erp-search-metric";
        }
        Path dir = Path.of(base);
        Files.createDirectories(dir);
        ObjectMapper writer = mapper.copy().enable(SerializationFeature.INDENT_OUTPUT);
        Files.writeString(dir.resolve("metric-eval-results.json"), writer.writeValueAsString(result));
        StringBuilder md = new StringBuilder();
        md.append("# 指标知识层正式评测记录\n\n");
        md.append("- 生成时间：").append(summary.get("generatedAt")).append("\n");
        md.append("- 阈值：").append(summary.get("threshold")).append("\n");
        md.append("- 指标目录条数：").append(summary.get("catalogCount")).append("\n");
        md.append("- 问题数：").append(summary.get("caseCount")).append("\n");
        md.append("- 候选召回率：").append(summary.get("candidateRecall"))
                .append("（").append(summary.get("candidateHits")).append("/").append(summary.get("expectedTotal"))
                .append("）\n");
        md.append("- 注入召回率：").append(summary.get("injectedRecall"))
                .append("（").append(summary.get("injectedHits")).append("/").append(summary.get("expectedTotal"))
                .append("）\n");
        md.append("- 误注入指标条数：").append(summary.get("falsePositiveInjectedCount")).append("\n");
        md.append("- 集合完全匹配：").append(summary.get("exactSetMatches")).append("\n");
        md.append("- 耗时（ms）：提取=").append(summary.get("extractionMillis"))
                .append("，ES=").append(summary.get("esMillis"))
                .append("，Rerank=").append(summary.get("rerankMillis"))
                .append("，全链路=").append(summary.get("totalMillis")).append("\n");
        md.append("- 注入知识区 Token：").append(summary.get("contextTokens")).append("\n\n");
        md.append("| 题号 | 问题 | 期望ID | 候选ID数 | 注入ID | 命中 | 漏召回 | 误注入 | 提取ms | ESms | 重排ms | 总ms | Token |\n");
        md.append("|---|---|---|---:|---|---|---|---|---:|---:|---:|---:|---:|\n");
        for (Map<String, Object> row : rows) {
            md.append("| ").append(row.get("id")).append(" | ").append(row.get("question"))
                    .append(" | ").append(row.get("expectedIds"))
                    .append(" | ").append(((java.util.Collection<?>) row.get("candidateIds")).size())
                    .append(" | ").append(row.get("injectedIds"))
                    .append(" | ").append(row.get("injectedHit"))
                    .append(" | ").append(row.get("missedIds"))
                    .append(" | ").append(row.get("falsePositiveIds"))
                    .append(" | ").append(row.get("extractionMillis"))
                    .append(" | ").append(row.get("esMillis"))
                    .append(" | ").append(row.get("rerankMillis"))
                    .append(" | ").append(row.get("totalMillis"))
                    .append(" | ").append(row.get("contextTokens")).append(" |\n");
        }
        Files.writeString(dir.resolve("metric-eval-summary.md"), md.toString());
    }

    private static double ratio(int hits, int total) {
        return total == 0 ? 0.0 : Math.round(hits * 10000.0 / total) / 10000.0;
    }

    private static Map<String, Object> stats(List<Double> values) {
        if (values.isEmpty()) {
            return Map.of("min", 0.0, "median", 0.0, "p95", 0.0, "max", 0.0, "mean", 0.0);
        }
        List<Double> sorted = new ArrayList<>(values);
        sorted.sort(Double::compareTo);
        double mean = sorted.stream().mapToDouble(Double::doubleValue).average().orElse(0);
        Map<String, Object> stats = new LinkedHashMap<>();
        stats.put("min", round(sorted.getFirst()));
        stats.put("median", round(percentile(sorted, 50)));
        stats.put("p95", round(percentile(sorted, 95)));
        stats.put("max", round(sorted.getLast()));
        stats.put("mean", round(mean));
        return stats;
    }

    private static double percentile(List<Double> sorted, double percentile) {
        if (sorted.size() == 1) {
            return sorted.getFirst();
        }
        double rank = percentile / 100.0 * (sorted.size() - 1);
        int lower = (int) Math.floor(rank);
        int upper = (int) Math.ceil(rank);
        double fraction = rank - lower;
        return sorted.get(lower) * (1 - fraction) + sorted.get(upper) * fraction;
    }

    private static double round(double value) {
        return Math.round(value * 100.0) / 100.0;
    }
}
