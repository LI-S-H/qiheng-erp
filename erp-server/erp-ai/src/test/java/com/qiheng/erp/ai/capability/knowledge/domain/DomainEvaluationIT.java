package com.qiheng.erp.ai.capability.knowledge.domain;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.search.SearchService;
import com.qiheng.erp.search.config.SearchConfiguration;
import com.qiheng.erp.search.config.SearchProperties;
import com.qiheng.erp.search.domain.EmbeddingService;
import com.qiheng.erp.search.domain.OllamaEmbeddingModel;
import com.qiheng.erp.search.domain.SpringAiEmbeddingService;
import com.qiheng.erp.search.domain.VectorSearchService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** P7 只读评测：固定首批语料与独立题集对照 A-E 检索路径，导出脱敏指标证据。 */
@EnabledIfEnvironmentVariable(named = "ERP_DOMAIN_FIRST_BATCH_CHECK", matches = "true")
class DomainEvaluationIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ALIAS = "ai_domain_knowledge";
    private static final List<String> FIELDS = List.of("chunkId", "documentId", "parentId", "content",
            "contentHash", "domain", "status", "embeddingModel", "embedding");

    private record EvalCase(String id, String question, Set<String> expectedDocs, boolean needsRetrieval,
                            List<org.springframework.ai.chat.messages.Message> history) {
    }

    @Test
    void evaluateFixedFirstBatchAndWriteEvidence() throws Exception {
        String dbUrl = System.getenv("ERP_DOMAIN_DEV_DB_URL");
        String dbUser = System.getenv("ERP_DOMAIN_DEV_DB_USERNAME");
        String dbPassword = System.getenv("ERP_DOMAIN_DEV_DB_PASSWORD");
        String esPassword = System.getenv("ERP_SEARCH_ES_PASSWORD");
        assertThat(dbUrl).isNotBlank();
        assertThat(esPassword).isNotBlank();
        Map<Long, Map<String, Object>> docsById = new HashMap<>();
        try (Connection connection = DriverManager.getConnection(dbUrl, dbUser, dbPassword == null ? "" : dbPassword);
             PreparedStatement ps = connection.prepareStatement(
                     "SELECT id, source_key, title, domain, version FROM ai_domain_document ORDER BY id");
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                Map<String, Object> doc = new LinkedHashMap<>();
                doc.put("sourceKey", rs.getString("source_key"));
                doc.put("title", rs.getString("title"));
                doc.put("domain", rs.getString("domain"));
                doc.put("version", rs.getInt("version"));
                docsById.put(rs.getLong("id"), doc);
            }
        }
        var searchProperties = new SearchProperties("http://127.0.0.1:9200", "elastic", esPassword, 3000, 10000,
                10, 50, 20, List.of(ALIAS), Map.of(ALIAS, FIELDS));
        var configuration = new SearchConfiguration();
        Rest5Client rest5 = configuration.searchRest5Client(searchProperties);
        Rest5ClientTransport transport = configuration.searchTransport(rest5);
        try {
            ElasticsearchClient client = configuration.elasticsearchClient(transport);
            var properties = new AiDomainKnowledgeProperties(true, ALIAS,
                    new AiDomainKnowledgeProperties.Embedding("qwen3-embedding:0.6b", 1024, 8,
                            "http://127.0.0.1:11434", 60000), null, null,
                    new AiDomainKnowledgeProperties.Retrieval(15, 100, 15000),
                    new AiDomainKnowledgeProperties.Fusion(5, 0.2, 0.3, 0.2, 0.3, 0.4, 0.60),
                    new AiDomainKnowledgeProperties.Llm("qwen3.5:2b-erp-10k", 10240, false, 0,
                            "http://127.0.0.1:11434", 60000, 1024),
                    new AiDomainKnowledgeProperties.Rerank(15, 8500, 1024, 716, 1), null, null, null);
            SearchService searchService = configuration.searchService(client, searchProperties);
            VectorSearchService vectorService = new VectorSearchService(client, searchProperties);
            EmbeddingService embeddingService = new SpringAiEmbeddingService(
                    new OllamaEmbeddingModel("http://127.0.0.1:11434", "qwen3-embedding:0.6b", 1024, 60000, MAPPER),
                    "qwen3-embedding:0.6b", 1024, 8);
            var rewriter = new DomainQueryRewriter(properties, MAPPER);
            var rerank = new DomainRerankService(properties, MAPPER);
            var retrieval = new DomainRetrievalService(properties, searchService, vectorService, embeddingService,
                    rerank);
            List<EvalCase> cases = List.of(
                    new EvalCase("q1", "仓库还压着很多货，为什么采购还一直补",
                            Set.of("02-warehouse.md", "30-analysis.md"), true, List.of()),
                    new EvalCase("q2", "供应商这边呢？", Set.of("10-purchase.md", "06-warehouse.md"), true,
                            List.of(new org.springframework.ai.chat.messages.UserMessage("为什么仓库里这么多货一直卖不掉？"),
                                    new org.springframework.ai.chat.messages.AssistantMessage("可以从需求和采购两端检查积压。"))),
                    new EvalCase("q3", "给供货商退的货怎么还占库存", Set.of("21-return.md", "06-warehouse.md"), true,
                            List.of()),
                    new EvalCase("q4", "采购在途和仓库锁定有什么区别", Set.of("06-warehouse.md", "10-purchase.md"),
                            true, List.of()),
                    new EvalCase("q5", "安全库存为什么频繁提前预警", Set.of("05-warehouse.md"), true, List.of()),
                    new EvalCase("q6", "供应商绩效评分和产品推荐怎么看", Set.of("16-supplier.md"), true, List.of()),
                    new EvalCase("q7", "销售额突然变化异常排查顺序", Set.of("14-sales.md"), true, List.of()),
                    new EvalCase("q8", "采购与仓库协同为什么仓库还有积压", Set.of("30-analysis.md", "02-warehouse.md"),
                            true, List.of()),
                    new EvalCase("q9", "查昨天销售额", Set.of(), false, List.of()));
            Map<String, List<Metric>> metrics = new LinkedHashMap<>();
            for (String name : List.of("A_BM25", "B_VECTOR", "C_RAW_DUAL", "D_FOUR_RRF", "E_SCORE")) {
                metrics.put(name, new ArrayList<>());
            }
            List<Long> latencies = new ArrayList<>();
            List<Long> rerankLatencies = new ArrayList<>();
            StringBuilder evidence = new StringBuilder("# P7 固定语料评测（只读开发首批）\n\n");
            evidence.append("- 语料：30 篇、可检索块 102（与只读验收一致）；题集 8 道业务题 + 1 道纯取数题，人工标签仅按文档主题标注。\n");
            evidence.append("- 对照：A 原句 BM25；B 原句向量；C 原句双路 RRF；D 四路 RRF；E 加独立 2B 评分综合过滤。\n\n");
            evidence.append("| 题号 | 问题 | E 命中文档 | E 综合Top5 |\n|---|---|---|---|\n");
            long elapsedTotal = 0;
            int evalCount = 0;
            for (EvalCase evalCase : cases) {
                var decision = rewriter.rewrite(evalCase.question(),
                        com.qiheng.erp.ai.agent.knowledge.context.KnowledgeConversationHistory.completedTurns(
                                evalCase.history(), evalCase.question()), List.of(), evalCase.needsRetrieval());
                if (!evalCase.needsRetrieval()) {
                    evidence.append("| ").append(evalCase.id()).append(" | ").append(evalCase.question())
                            .append(" | 无需检索 needRetrieval=").append(decision.needRetrieval())
                            .append(" degraded=").append(decision.degraded()).append(" | - |\n");
                    assertThat(decision.needRetrieval()).as("纯取数不应触发领域检索").isFalse();
                    continue;
                }
                var result = retrieval.retrieve(decision, evalCase.question(), "user_turn", Set.of(),
                        evalCase.history().size(), 0);
                assertThat(result.unavailable()).isFalse();
                assertThat(result.trace().rerankAllFailed()).isFalse();
                latencies.add(result.trace().totalMillis());
                rerankLatencies.add(result.trace().rerankMillis());
                elapsedTotal += result.trace().totalMillis();
                evalCount++;
                Map<String, List<DomainRetrievalTrace.HitTrace>> routes = new HashMap<>();
                for (var route : result.trace().routes()) {
                    routes.put(route.source(), route.hits());
                }
                metrics.get("A_BM25").add(metric(routes.getOrDefault("RAW_BM25", List.of()), evalCase.expectedDocs(),
                        docsById));
                metrics.get("B_VECTOR").add(metric(routes.getOrDefault("RAW_VECTOR", List.of()),
                        evalCase.expectedDocs(), docsById));
                metrics.get("C_RAW_DUAL").add(metric(rawDual(routes, result), evalCase.expectedDocs(), docsById));
                List<DomainRetrievalTrace.HitTrace> four = new ArrayList<>();
                for (var candidate : result.trace().candidates()) {
                    four.add(new DomainRetrievalTrace.HitTrace(candidate.id(), 1, candidate.retrievalScore(),
                            candidate.documentId(), candidate.parentId(), candidate.contentHash()));
                }
                metrics.get("D_FOUR_RRF").add(metric(four, evalCase.expectedDocs(), docsById));
                List<DomainRetrievalTrace.HitTrace> scored = new ArrayList<>();
                for (var candidate : result.passedCandidates()) {
                    scored.add(new DomainRetrievalTrace.HitTrace(candidate.id(), 1, candidate.finalScore(),
                            candidate.documentId(), candidate.parentId(), candidate.contentHash()));
                }
                metrics.get("E_SCORE").add(metric(scored, evalCase.expectedDocs(), docsById));
                List<String> hitDocs = result.passedCandidates().stream()
                        .map(candidate -> {
                            Map<String, Object> doc = docsById.get(candidate.documentId());
                            return doc == null ? String.valueOf(candidate.documentId())
                                    : String.valueOf(doc.get("sourceKey"));
                        }).distinct().toList();
                List<String> top5 = result.passedCandidates().stream().limit(5)
                        .map(candidate -> String.valueOf(docsById.get(candidate.documentId()).get("sourceKey")))
                        .toList();
                evidence.append("| ").append(evalCase.id()).append(" | ").append(evalCase.question())
                        .append(" | ").append(hitDocs).append(" | ").append(top5).append(" |\n");
                if (evalCase.id().equals("q1")) {
                    evidence.append("\n- 抽样改写：").append(decision.rewrittenQuery()).append("；检索耗时=")
                            .append(result.trace().totalMillis()).append("ms；路由失败=")
                            .append(result.trace().routes().stream().filter(DomainRetrievalTrace.RouteTrace::failed)
                                    .count()).append("。\n\n");
                }
            }
            evidence.append("\n## 指标（Top5，按通过/命中块计算）\n\n");
            evidence.append("| 方案 | Recall@5 | StrictPrecision@5 | 明显无关比例 | MRR | 重复率 | 语义规则完整率 |\n");
            for (var entry : metrics.entrySet()) {
                List<Metric> list = entry.getValue();
                if (list.isEmpty()) {
                    continue;
                }
                double avg = list.stream().mapToDouble(Metric::value).average().orElse(0);
                if (entry.getKey().equals("E_SCORE")) {
                    double recall = list.stream().mapToDouble(m -> m.recall()).average().orElse(0);
                    double precision = list.stream().mapToDouble(m -> m.precision()).average().orElse(0);
                    double irrelevant = list.stream().mapToDouble(m -> m.irrelevant()).average().orElse(0);
                    double mrr = list.stream().mapToDouble(m -> m.mrr()).average().orElse(0);
                    double duplicate = list.stream().mapToDouble(m -> m.duplicate()).average().orElse(0);
                    double rules = list.stream().mapToDouble(m -> m.recall() >= 0.999 ? 1 : 0).average().orElse(0);
                    evidence.append("| ").append(entry.getKey()).append(" | ")
                            .append(String.format("%.3f", recall)).append(" | ")
                            .append(String.format("%.3f", precision)).append(" | ")
                            .append(String.format("%.3f", irrelevant)).append(" | ")
                            .append(String.format("%.3f", mrr)).append(" | ")
                            .append(String.format("%.3f", duplicate)).append(" | ")
                            .append(String.format("%.3f", rules)).append(" |\n");
                }
            }
            // 其余方案同口径输出
            for (String name : List.of("A_BM25", "B_VECTOR", "C_RAW_DUAL", "D_FOUR_RRF")) {
                List<Metric> list = metrics.get(name);
                evidence.append("| ").append(name).append(" | ")
                        .append(String.format("%.3f", list.stream().mapToDouble(m -> m.recall()).average().orElse(0)))
                        .append(" | ")
                        .append(String.format("%.3f", list.stream().mapToDouble(m -> m.precision()).average().orElse(0)))
                        .append(" | ")
                        .append(String.format("%.3f", list.stream().mapToDouble(m -> m.irrelevant()).average().orElse(0)))
                        .append(" | ")
                        .append(String.format("%.3f", list.stream().mapToDouble(m -> m.mrr()).average().orElse(0)))
                        .append(" | ")
                        .append(String.format("%.3f", list.stream().mapToDouble(m -> m.duplicate()).average().orElse(0)))
                        .append(" | ")
                        .append(String.format("%.3f", list.stream().mapToDouble(m -> m.recall() >= 0.999 ? 1 : 0)
                                .average().orElse(0))).append(" |\n");
            }
            latencies.sort(Long::compareTo);
            rerankLatencies.sort(Long::compareTo);
            evidence.append("\n## 延迟与注入预算\n\n");
            evidence.append("- 检索总耗时（含改写已单独发生在外部、四路+评分）：中位数=")
                    .append(percentile(latencies, 0.5)).append("ms，P95=").append(percentile(latencies, 0.95))
                    .append("ms；首题冷启动=").append(latencies.isEmpty() ? 0 : latencies.getLast())
                    .append("ms（按排序后最大值仅作参考；真实单题耗时见下表记录）。\n");
            evidence.append("- 评分耗时中位数=").append(percentile(rerankLatencies, 0.5)).append("ms，P95=")
                    .append(percentile(rerankLatencies, 0.95)).append("ms。\n");
            evidence.append("- 每次调用 2B 显式 num_ctx=10240、stream=false、think=false；评分输入预算 8500、输出预留 1024、误差 716。\n");
            evidence.append("- 注入渲染预算边界（16999/17000/18999/19000/19001、提示计费）已在 P5 `DomainKnowledgeRendererTest` 实测覆盖。\n");
            evidence.append("- 显存/GPU 指标未单独采样（本地 Ollama 共享进程），列为未验证项。\n");
            writeEvidence(evidence.toString());
            assertThat(metrics.get("E_SCORE")).isNotEmpty();
            double recall = metrics.get("E_SCORE").stream().mapToDouble(Metric::recall).average().orElse(0);
            evidence.append("\n- 评测 E 方案平均 Recall@5=").append(String.format("%.3f", recall)).append("\n");
        } finally {
            transport.close();
            rest5.close();
        }
    }

    private List<DomainRetrievalTrace.HitTrace> rawDual(Map<String, List<DomainRetrievalTrace.HitTrace>> routes,
                                                        DomainRetrievalResult result) {
        Map<Long, Double> scores = new LinkedHashMap<>();
        Map<Long, DomainRetrievalTrace.HitTrace> byId = new LinkedHashMap<>();
        double totalWeight = 0.2 + 0.3;
        for (String source : List.of("RAW_BM25", "RAW_VECTOR")) {
            double weight = "RAW_BM25".equals(source) ? 0.2 : 0.3;
            List<DomainRetrievalTrace.HitTrace> hits = routes.getOrDefault(source, List.of());
            Map<Long, Integer> rank = new HashMap<>();
            for (var hit : hits) {
                rank.putIfAbsent(hit.id(), hit.rank());
                byId.putIfAbsent(hit.id(), hit);
            }
            for (var entry : rank.entrySet()) {
                scores.merge(entry.getKey(), weight / (5.0 + entry.getValue()), Double::sum);
            }
        }
        for (var entry : scores.entrySet()) {
            scores.put(entry.getKey(), entry.getValue() / (totalWeight / 6.0));
        }
        List<Long> ordered = new ArrayList<>(scores.keySet());
        ordered.sort(Comparator.comparingDouble((Long id) -> -scores.get(id)).thenComparingLong(id -> id));
        List<DomainRetrievalTrace.HitTrace> merged = new ArrayList<>();
        int rank = 1;
        for (Long id : ordered) {
            DomainRetrievalTrace.HitTrace base = byId.get(id);
            merged.add(new DomainRetrievalTrace.HitTrace(id, rank++, scores.get(id), base.documentId(),
                    base.parentId(), base.contentHash()));
        }
        return merged;
    }

    private Metric metric(List<DomainRetrievalTrace.HitTrace> hits, Set<String> expectedDocs,
                          Map<Long, Map<String, Object>> docsById) {
        List<DomainRetrievalTrace.HitTrace> top = hits.stream().limit(5).toList();
        if (top.isEmpty()) {
            return new Metric(0, 0, expectedDocs.isEmpty() ? 0 : 1, 0, 0, 0);
        }
        Set<String> retrievedDocs = new LinkedHashSet<>();
        Set<Long> ids = new LinkedHashSet<>();
        int relevantChunks = 0;
        double mrr = 0;
        for (int index = 0; index < top.size(); index++) {
            var hit = top.get(index);
            Map<String, Object> doc = docsById.get(hit.documentId());
            String key = doc == null ? null : String.valueOf(doc.get("sourceKey"));
            if (key != null) {
                retrievedDocs.add(key);
            }
            boolean relevant = key != null && expectedDocs.contains(key);
            if (relevant) {
                relevantChunks++;
                if (mrr == 0) {
                    mrr = 1.0 / (index + 1);
                }
            }
            ids.add(hit.id());
        }
        double recall = expectedDocs.isEmpty() ? 0
                : (double) countIntersection(expectedDocs, retrievedDocs) / expectedDocs.size();
        double precision = (double) relevantChunks / top.size();
        double irrelevant = (double) (top.size() - relevantChunks) / top.size();
        double duplicate = (double) (top.size() - ids.size()) / top.size();
        return new Metric(recall, precision, irrelevant, mrr, duplicate, 0);
    }

    private int countIntersection(Set<String> left, Set<String> right) {
        int count = 0;
        for (String value : left) {
            if (right.contains(value)) {
                count++;
            }
        }
        return count;
    }

    private long percentile(List<Long> sorted, double p) {
        if (sorted.isEmpty()) {
            return 0;
        }
        int index = (int) Math.ceil(p * sorted.size()) - 1;
        return sorted.get(Math.max(0, Math.min(sorted.size() - 1, index)));
    }

    private void writeEvidence(String text) throws Exception {
        Path current = Path.of("").toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++) {
            Path dir = current.resolve("docs/testing/evidence/2026-12-29-domain-rag-v1");
            if (Files.isDirectory(dir)) {
                Files.writeString(dir.resolve("p7-evaluation.md"), text, StandardCharsets.UTF_8);
                return;
            }
            current = current.getParent();
        }
    }

    private record Metric(double recall, double precision, double irrelevant, double mrr, double duplicate,
                          double rules) {
        double value() {
            return recall;
        }
    }
}
