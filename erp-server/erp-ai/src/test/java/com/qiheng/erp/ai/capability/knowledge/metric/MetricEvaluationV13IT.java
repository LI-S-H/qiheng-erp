package com.qiheng.erp.ai.capability.knowledge.metric;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.capability.sql.DataScope;
import com.qiheng.erp.ai.capability.sql.SchemaProvider;
import com.qiheng.erp.ai.infrastructure.config.properties.AiMetricProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiMetric;
import com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot;
import com.qiheng.erp.search.KeywordSearchRequest;
import com.qiheng.erp.search.ExactSearchRequest;
import com.qiheng.erp.search.config.RerankProperties;
import com.qiheng.erp.search.rerank.OllamaRerankService;
import com.qiheng.erp.search.rerank.QwenRerankService;
import com.qiheng.erp.search.rerank.RerankCandidate;
import com.qiheng.erp.search.rerank.RerankRequest;
import com.qiheng.erp.search.rerank.RerankResult;
import com.qiheng.erp.search.rerank.RerankService;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * V1.3 真实评测：旧 15 题固定候选并排比较旧 Qwen reranker 与新 Ollama 2B JSON 评分；
 * 55 条真实目录（54 启用）上用新评分、真实 ES/MySQL/Ollama 验证召回、权限、时效与多轮。
 * 只创建临时 ES 别名，不修改开发索引或指标数据。
 */
@EnabledIfEnvironmentVariable(named = "ERP_METRIC_IT", matches = "true")
class MetricEvaluationV13IT {

    private static final double THRESHOLD = 0.70;
    private static final AtomicInteger SEQ = new AtomicInteger();

    private record EvalCase(String id, String question, Set<Long> expected, List<String> permissions, String note) {
    }

    @Test
    void evaluatesFixedReplayAndReal55Catalog() throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        Path evidenceDir = evidenceDir();
        Files.createDirectories(evidenceDir);
        String ollamaUrl = System.getenv().getOrDefault("ERP_AI_METRIC_OLLAMA_URL", "http://127.0.0.1:11434");
        String model = System.getenv().getOrDefault("ERP_AI_METRIC_OLLAMA_MODEL", "qwen3.5:2b");
        String oldRerankUrl = System.getenv().getOrDefault("ERP_SEARCH_RERANK_URL",
                "http://127.0.0.1:18087/v1/rerank");
        String alias = "ai_metric_v13_eval_" + System.currentTimeMillis() + "_" + SEQ.incrementAndGet();
        MetricIntegrationSupport support = new MetricIntegrationSupport(alias,
                System.getenv().getOrDefault("ERP_SEARCH_ES_URL", "http://127.0.0.1:9200"));
        ServiceHolder holder = new ServiceHolder();
        try {
            support.deleteTestRows();
            List<AiMetric> allRows = support.mapper.selectAllNotDeleted();
            assertThat(allRows).hasSize(55);
            assertThat(allRows.stream().filter(row -> Integer.valueOf(1).equals(row.getStatus())).count())
                    .isEqualTo(54);
            MetricIndexService indexService = new MetricIndexService(support.mapper, support.indices,
                    support.documents, properties(alias, true));
            MetricSyncReport rebuild = indexService.rebuildAll();
            assertThat(rebuild.success()).as(rebuild.error() + " " + rebuild.failures()).isTrue();
            assertThat(rebuild.succeeded()).isEqualTo(55);

            OllamaRerankService newScorer = new OllamaRerankService(ollamaUrl, model, 5000,
                    MetricRerankPrompt.SYSTEM_PROMPT, mapper);
            OllamaRerankService coldScorer = new OllamaRerankService(ollamaUrl, model, 60000,
                    MetricRerankPrompt.SYSTEM_PROMPT, mapper);
            QwenRerankService oldScorer = new QwenRerankService(new RerankProperties(oldRerankUrl, null,
                    2000, 10000), mapper);
            Map<String, Object> fixedReplay = evaluateFixedReplay(support, oldScorer, newScorer, coldScorer, mapper);
            Map<String, Object> realCatalog = evaluateRealCatalog(support, alias, holder,
                    newScorer, coldScorer, mapper, ollamaUrl, model);
            writeEvidence(evidenceDir, mapper, fixedReplay, realCatalog);
        } finally {
            if (holder.service != null) {
                holder.service.close();
            }
            support.close();
        }
    }

    private Map<String, Object> evaluateFixedReplay(MetricIntegrationSupport support, RerankService oldScorer,
                                                    RerankService newScorer, RerankService coldScorer,
                                                    ObjectMapper mapper) throws Exception {
        Path oldFile = repoRoot().resolve("docs/testing/evidence/2026-12-28-erp-search-metric/metric-eval-results.json");
        JsonNode old = mapper.readTree(oldFile.toFile());
        List<JsonNode> cases = new ArrayList<>();
        Set<Long> allIds = new LinkedHashSet<>();
        for (JsonNode node : old.path("cases")) {
            cases.add(node);
            for (JsonNode id : node.path("candidateIds")) {
                allIds.add(id.asLong());
            }
        }
        Map<Long, AiMetric> rows = new LinkedHashMap<>();
        for (AiMetric row : support.mapper.selectAnyByIds(allIds)) {
            rows.put(row.getId(), row);
        }
        // 冷启动单独记录，随后用同一候选做一次评分预热。
        JsonNode first = cases.getFirst();
        List<RerankCandidate> oldFirst = oldCandidates(first, rows);
        List<RerankCandidate> newFirst = newCandidates(first, rows);
        long oldCold = timed(() -> oldScorer.rerank(new RerankRequest(first.path("question").asText(), oldFirst,
                null)));
        long newCold = timed(() -> coldScorer.rerank(new RerankRequest(first.path("question").asText(), newFirst,
                null)));
        List<Map<String, Object>> rowsOut = new ArrayList<>();
        List<Double> oldTimes = new ArrayList<>();
        List<Double> newTimes = new ArrayList<>();
        int expectedTotal = 0;
        int oldHits = 0;
        int newHits = 0;
        int oldFalse = 0;
        int newFalse = 0;
        int oldExact = 0;
        int newExact = 0;
        for (JsonNode node : cases) {
            String question = node.path("question").asText();
            Set<Long> expected = longSet(node.path("expectedIds"));
            List<RerankCandidate> oldDocs = oldCandidates(node, rows);
            List<RerankCandidate> newDocs = newCandidates(node, rows);
            long[] oldElapsed = new long[1];
            RerankResult oldResult = oldDocs.isEmpty() ? new RerankResult("", List.of(), 0)
                    : timedResult(oldElapsed, () -> oldScorer.rerank(new RerankRequest(question, oldDocs, null)));
            long[] newElapsed = new long[1];
            RerankResult newResult = newDocs.isEmpty() ? new RerankResult("", List.of(), 0)
                    : timedResult(newElapsed, () -> newScorer.rerank(new RerankRequest(question, newDocs, null)));
            Set<Long> oldPassed = passedIds(oldResult, THRESHOLD);
            Set<Long> newPassed = passedIds(newResult, THRESHOLD);
            int oldHit = (int) expected.stream().filter(oldPassed::contains).count();
            int newHit = (int) expected.stream().filter(newPassed::contains).count();
            int oldFp = (int) oldPassed.stream().filter(id -> !expected.contains(id)).count();
            int newFp = (int) newPassed.stream().filter(id -> !expected.contains(id)).count();
            expectedTotal += expected.size();
            oldHits += oldHit;
            newHits += newHit;
            oldFalse += oldFp;
            newFalse += newFp;
            if (oldPassed.equals(expected)) {
                oldExact++;
            }
            if (newPassed.equals(expected)) {
                newExact++;
            }
            oldTimes.add((double) oldElapsed[0]);
            newTimes.add((double) newElapsed[0]);
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", node.path("id").asText());
            row.put("question", question);
            row.put("expectedIds", expected);
            row.put("oldPassedIds", oldPassed);
            row.put("newPassedIds", newPassed);
            row.put("oldHit", oldHit + "/" + expected.size());
            row.put("newHit", newHit + "/" + expected.size());
            row.put("oldFalsePositiveIds", oldPassed.stream().filter(id -> !expected.contains(id)).toList());
            row.put("newFalsePositiveIds", newPassed.stream().filter(id -> !expected.contains(id)).toList());
            row.put("oldMillis", oldElapsed[0]);
            row.put("newMillis", newElapsed[0]);
            rowsOut.add(row);
        }
        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("caseCount", cases.size());
        summary.put("expectedTotal", expectedTotal);
        summary.put("replayMode", "近似回放：沿用旧候选 ID 与期望 ID，候选正文取当前库定义（旧证据未保存正文版本）");
        summary.put("threshold", THRESHOLD);
        summary.put("oldColdMillis", oldCold);
        summary.put("newColdMillis", newCold);
        summary.put("oldCorrect", oldHits);
        summary.put("newCorrect", newHits);
        summary.put("oldRecall", ratio(oldHits, expectedTotal));
        summary.put("newRecall", ratio(newHits, expectedTotal));
        summary.put("oldFalsePositiveCount", oldFalse);
        summary.put("newFalsePositiveCount", newFalse);
        summary.put("oldExactSetMatches", oldExact + "/" + cases.size());
        summary.put("newExactSetMatches", newExact + "/" + cases.size());
        summary.put("oldMillis", stats(oldTimes));
        summary.put("newMillis", stats(newTimes));
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("summary", summary);
        result.put("cases", rowsOut);
        return result;
    }

    private Map<String, Object> evaluateRealCatalog(MetricIntegrationSupport support, String alias,
                                                    ServiceHolder holder, OllamaRerankService scorer,
                                                    OllamaRerankService coldScorer, ObjectMapper mapper,
                                                    String ollamaUrl, String model) throws Exception {
        Map<List<String>, AuthorizedSchemaSnapshot> snapshotCache = new LinkedHashMap<>();
        SchemaProvider schemaProvider = permissions -> snapshotCache.computeIfAbsent(List.copyOf(permissions),
                this::snapshotForPermissions);
        AiMetricProperties props = properties(alias, true);
        MetricKnowledgeService service = new MetricKnowledgeService(props, support.search, scorer,
                support.mapper, new OllamaMetricExtractor(props, mapper), schemaProvider, mapper);
        holder.service = service;
        // 冷启动记录：提取和评分各用一次长超时调用预热，记录冷启动耗时；随后评测为热请求。
        AiMetricProperties warmProps = new AiMetricProperties(true, alias, 10, 5f, 4f, 3f, 1f, THRESHOLD,
                2, 20, 12000, 30, 3, true, 256, 60000,
                new AiMetricProperties.Extractor(ollamaUrl, model, 60000, 4, 32));
        OllamaMetricExtractor warmExtractor = new OllamaMetricExtractor(warmProps, mapper);
        long extractorCold = timed(() -> warmExtractor.extract("你好", "", List.of("库存金额", "滞销"),
                Duration.ofSeconds(60)));
        long scorerCold = timed(() -> coldScorer.rerank(RerankRequest.builder().query("你好")
                .candidate(new RerankCandidate("1005", "名称：库存金额\n定义：测试")).build()));
        List<EvalCase> cases = List.of(
                new EvalCase("V01", "统计今年已审核有效销售订单的销售额。", Set.of(1008L), List.of("*"), "标准名称"),
                new EvalCase("V02", "最近哪些商品卖得慢，还占用大量库存资金？",
                        Set.of(1005L, 1006L, 1007L), List.of("*"), "口语化多指标"),
                new EvalCase("V03", "哪些货已经超过90天没有销售出库，还压在仓库里？", Set.of(1006L),
                        List.of("*"), "滞销口语"),
                new EvalCase("V04", "按现在的卖货速度，仓库里的库存大概还要多少天才能卖完？", Set.of(1007L),
                        List.of("*"), "周转天数口语"),
                new EvalCase("V05", "客户信用额度是多少？", Set.of(1041L), List.of("*"), "后段ID-客户"),
                new EvalCase("V06", "供应商综合分怎么计算？", Set.of(1046L), List.of("*"), "后段ID-供应商"),
                new EvalCase("V07", "平均到货周期怎么算？", Set.of(1055L), List.of("*"), "后段ID-交期"),
                new EvalCase("V08", "今年审核通过的有效采购订单金额合计是多少？", Set.of(1011L),
                        List.of("*"), "采购成交额"),
                new EvalCase("V09", "已审核但还没全部入库的采购订单还有多少数量没有到货？", Set.of(1012L),
                        List.of("*"), "在途采购量"),
                new EvalCase("V10", "销售订单按期出库的比例怎么算？", Set.of(1013L), List.of("*"), "履约率"),
                new EvalCase("V11", "当前可用库存低于安全库存时，缺口应该怎么计算？", Set.of(1003L),
                        List.of("*"), "风险缺口"),
                new EvalCase("V12", "工作台按两倍安全库存给的建议补货量怎么算？", Set.of(1004L),
                        List.of("*"), "建议补货量"),
                new EvalCase("V13", "商品账面库存减去锁定库存后还能卖的数量叫什么？", Set.of(1002L),
                        List.of("*"), "可用库存"),
                new EvalCase("V14", "呆滞库存占用了多少资金？", Set.of(1005L, 1006L), List.of("*"), "组合隐含"),
                new EvalCase("V15", "统计去年已确认销售出库数量", Set.of(1009L), List.of("*"), "实际出库"),
                new EvalCase("V16", "安全线覆盖率怎么计算？", Set.of(1045L), List.of("*"), "后段ID-覆盖率"),
                new EvalCase("V17", "销售退货申请量是多少？", Set.of(1022L), List.of("*"), "退货申请"),
                new EvalCase("V18", "创建一张采购订单", Set.of(), List.of("*"), "操作请求"),
                new EvalCase("V19", "你好，请问你能帮我做什么？", Set.of(), List.of("*"), "闲聊"),
                new EvalCase("V20", "供应商综合分是多少？", Set.of(), List.of("sales:query"), "低权限不可见"),
                // 补充题集：主评测迭代后新增，其中多项曾用于最终规则回归，仅作补充观察，不作为严格盲测。
                new EvalCase("H01", "本月有效销售订单一共有多少笔？", Set.of(1016L), List.of("*"), "补充-订单数"),
                new EvalCase("H02", "产品参考销售价是多少？", Set.of(1044L), List.of("*"), "补充-参考售价"),
                new EvalCase("H03", "供应商质量分是多少？", Set.of(1048L), List.of("*"), "补充-质量分"),
                new EvalCase("H04", "已整单收齐但晚于承诺日到货的采购订单数量是多少？", Set.of(1033L),
                        List.of("*"), "补充-延期单数"),
                new EvalCase("H05", "供应商对这个产品的最低订购量是多少？", Set.of(1052L),
                        List.of("*"), "补充-起订量"),
                new EvalCase("H06", "按供应商和产品查询最近一次采购成交价", Set.of(1054L),
                        List.of("*"), "补充-最近成交价"),
                new EvalCase("H07", "当前有效的采购报价怎么查？", Set.of(1053L), List.of("*"), "补充-有效报价"),
                new EvalCase("H08", "采购订单已经实际入库的商品数量合计是多少？", Set.of(1020L),
                        List.of("*"), "补充-采购入库量"),
                new EvalCase("H09", "产品的安全库存阈值是多少？", Set.of(1042L), List.of("*"), "补充-安全库存"),
                new EvalCase("H10", "上个月销售退货单已经批准的数量是多少？", Set.of(1027L),
                        List.of("*"), "补充-已审批退货量")
        );
        List<Map<String, Object>> rows = new ArrayList<>();
        List<Double> totals = new ArrayList<>();
        List<Double> extractions = new ArrayList<>();
        List<Double> esTimes = new ArrayList<>();
        List<Double> rerankTimes = new ArrayList<>();
        int expectedTotal = 0;
        int candidateHits = 0;
        int injectedHits = 0;
        int falseInjected = 0;
        int exactMatches = 0;
        int timeoutCount = 0;
        int overFiveSeconds = 0;
        int heldoutExpected = 0;
        int heldoutCandidateHits = 0;
        int heldoutInjectedHits = 0;
        int heldoutAdded = 0;
        int heldoutExact = 0;
        for (EvalCase testCase : cases) {
            boolean heldout = testCase.id().startsWith("H");
            MetricTurnResult turn = service.prepareTurn(1L, 990100L + cases.indexOf(testCase),
                    testCase.permissions(), testCase.question(), List.of(), null);
            Set<Long> candidateIds = new LinkedHashSet<>();
            for (var candidate : turn.trace().candidates()) {
                candidateIds.add(candidate.id());
            }
            Set<Long> injected = new LinkedHashSet<>(turn.metricContext().keySet());
            int hitCandidates = (int) testCase.expected().stream().filter(candidateIds::contains).count();
            int hitInjected = (int) testCase.expected().stream().filter(injected::contains).count();
            boolean timedOut = turn.trace().warnings().stream().anyMatch(w -> w.contains("超时"))
                    || MetricKnowledgeRuntime.from(turn).notices().stream().anyMatch(w -> w.contains("超时"));
            if (timedOut) {
                timeoutCount++;
            }
            if (turn.trace().totalMillis() > 5000) {
                overFiveSeconds++;
            }
            if (injected.equals(testCase.expected())) {
                exactMatches++;
            }
            expectedTotal += testCase.expected().size();
            candidateHits += hitCandidates;
            injectedHits += hitInjected;
            falseInjected += (int) injected.stream().filter(id -> !testCase.expected().contains(id)).count();
            if (heldout) {
                heldoutExpected += testCase.expected().size();
                heldoutCandidateHits += hitCandidates;
                heldoutInjectedHits += hitInjected;
                heldoutAdded += injected.size();
                if (injected.equals(testCase.expected())) {
                    heldoutExact++;
                }
            }
            totals.add((double) turn.trace().totalMillis());
            extractions.add((double) turn.trace().extractionMillis());
            esTimes.add((double) turn.trace().esMillis());
            rerankTimes.add((double) turn.trace().rerankMillis());
            Map<String, Object> row = new LinkedHashMap<>();
            row.put("id", testCase.id());
            row.put("note", testCase.note());
            row.put("question", testCase.question());
            row.put("permissions", testCase.permissions());
            row.put("expectedIds", testCase.expected());
            row.put("candidateIds", candidateIds);
            row.put("injectedIds", injected);
            row.put("candidateHit", hitCandidates + "/" + testCase.expected().size());
            row.put("injectedHit", hitInjected + "/" + testCase.expected().size());
            row.put("missedIds", testCase.expected().stream().filter(id -> !injected.contains(id)).toList());
            row.put("falsePositiveIds", injected.stream().filter(id -> !testCase.expected().contains(id)).toList());
            row.put("selectedIds", turn.trace().selectedIds());
            row.put("extraction", turn.trace().extraction());
            row.put("extractionMillis", turn.trace().extractionMillis());
            row.put("esMillis", turn.trace().esMillis());
            row.put("rerankMillis", turn.trace().rerankMillis());
            row.put("totalMillis", turn.trace().totalMillis());
            row.put("rerankCalled", turn.trace().rerankCalled());
            row.put("rerankSucceeded", turn.trace().rerankSucceeded());
            row.put("scores", turn.trace().scores());
            row.put("warnings", turn.trace().warnings());
            row.put("notices", MetricKnowledgeRuntime.from(turn).notices());
            row.put("timedOut", timedOut);
            row.put("renderedTokens", MetricKnowledgeRuntime.from(turn).rendered().tokens());
            row.put("includedIds", MetricKnowledgeRuntime.from(turn).rendered().includedIds());
            row.put("restrictedIds", MetricKnowledgeRuntime.from(turn).rendered().restrictedIds());
            rows.add(row);
        }
        // 多轮累积：第二轮复用 1005，只新增 1006，不重复评分已有指标。
        MetricTurnResult first = service.prepareTurn(1L, 990001L, List.of("*"), "查询库存金额", List.of(), null);
        MetricTurnResult second = service.prepareTurn(1L, 990001L, List.of("*"),
                "其中呆滞的商品占用了多少库存资金？",
                List.of(new com.qiheng.erp.ai.capability.knowledge.common.model.ConversationTurn(
                        "查询库存金额", "库存金额为参考价估算")),
                first.metricContext());
        // 权限：低权限查询只允许销售模块指标，供应商指标不能进入上下文。
        MetricTurnResult lowPermission = service.prepareTurn(1L, 990002L, List.of("sales:query"),
                "供应商综合分是多少？", List.of(), null);
        boolean lowPermissionOnlySales = lowPermission.metricContext().values().stream()
                .allMatch(definition -> definition != null && "sales".equals(definition.moduleCode()));
        boolean lowPermissionNoSupplier = !lowPermission.metricContext().containsKey(1046L);

        Map<String, Object> summary = new LinkedHashMap<>();
        summary.put("generatedAt", LocalDateTime.now().toString());
        summary.put("catalogCount", 55);
        summary.put("enabledCount", 54);
        summary.put("caseCount", cases.size());
        summary.put("threshold", THRESHOLD);
        summary.put("extractorColdMillis", extractorCold);
        summary.put("scorerColdMillis", scorerCold);
        summary.put("candidateRecall", ratio(candidateHits, expectedTotal));
        summary.put("injectedRecall", ratio(injectedHits, expectedTotal));
        summary.put("candidateHits", candidateHits + "/" + expectedTotal);
        summary.put("injectedHits", injectedHits + "/" + expectedTotal);
        summary.put("falsePositiveInjectedCount", falseInjected);
        summary.put("exactSetMatches", exactMatches + "/" + cases.size());
        summary.put("timeoutCount", timeoutCount);
        summary.put("overFiveSecondsCount", overFiveSeconds);
        summary.put("extractionMillis", stats(extractions));
        summary.put("esMillis", stats(esTimes));
        summary.put("rerankMillis", stats(rerankTimes));
        summary.put("totalMillis", stats(totals));
        summary.put("heldoutCaseCount", (int) cases.stream().filter(c -> c.id().startsWith("H")).count());
        summary.put("heldoutCandidateRecall", ratio(heldoutCandidateHits, heldoutExpected));
        summary.put("heldoutInjectedRecall", ratio(heldoutInjectedHits, heldoutExpected));
        summary.put("heldoutPrecision", heldoutAdded == 0 ? 0.0
                : ratio(heldoutInjectedHits, heldoutAdded));
        summary.put("heldoutExactMatches", heldoutExact + "/"
                + cases.stream().filter(c -> c.id().startsWith("H")).count());
        Map<String, Object> multiTurn = new LinkedHashMap<>();
        multiTurn.put("firstIds", first.metricContext().keySet());
        multiTurn.put("secondIds", second.metricContext().keySet());
        multiTurn.put("secondSelectedIds", second.trace().selectedIds());
        multiTurn.put("secondNotices", MetricKnowledgeRuntime.from(second).notices());
        multiTurn.put("secondRerankCalled", second.trace().rerankCalled());
        Map<String, Object> permission = new LinkedHashMap<>();
        permission.put("question", "供应商综合分是多少？");
        permission.put("permissions", List.of("sales:query"));
        permission.put("contextIds", lowPermission.metricContext().keySet());
        permission.put("contextModules", lowPermission.metricContext().values().stream()
                .map(MetricDefinition::moduleCode).distinct().toList());
        permission.put("onlySales", lowPermissionOnlySales);
        permission.put("noSupplier", lowPermissionNoSupplier);
        permission.put("notices", MetricKnowledgeRuntime.from(lowPermission).notices());
        Map<String, Object> result = new LinkedHashMap<>();
        result.put("summary", summary);
        result.put("cases", rows);
        result.put("firstTurnIds", first.metricContext().keySet());
        result.put("secondTurnIds", second.metricContext().keySet());
        result.put("secondTurnSelectedIds", second.trace().selectedIds());
        result.put("multiTurn", multiTurn);
        result.put("lowPermission", permission);
        assertThat(lowPermissionOnlySales).isTrue();
        assertThat(lowPermissionNoSupplier).isTrue();
        assertThat(second.metricContext().keySet()).containsAll(first.metricContext().keySet());
        assertThat(second.trace().selectedIds()).doesNotContainAnyElementsOf(first.metricContext().keySet());
        assertThat(timeoutCount).isZero();
        assertThat(overFiveSeconds).isZero();
        return result;
    }

    private AiMetricProperties properties(String alias, boolean real) {
        return new AiMetricProperties(true, alias, 10, 5f, 4f, 3f, 1f, THRESHOLD, 2, 20,
                12000, 30, 3, true, 256, 5000,
                new AiMetricProperties.Extractor(
                        System.getenv().getOrDefault("ERP_AI_METRIC_OLLAMA_URL", "http://127.0.0.1:11434"),
                        System.getenv().getOrDefault("ERP_AI_METRIC_OLLAMA_MODEL", "qwen3.5:2b"),
                        15000, 4, 32));
    }

    private AuthorizedSchemaSnapshot snapshotForPermissions(List<String> permissions) {
        // 通过环境数据库连接查询登记元数据；仅只读。
        try {
            String url = System.getenv("ERP_METRIC_IT_URL");
            String user = System.getenv("ERP_METRIC_IT_USER");
            String password = System.getenv("ERP_METRIC_IT_PASSWORD");
            DataScope scope = DataScope.of(permissions);
            List<AuthorizedSchemaSnapshot.Table> tables = new ArrayList<>();
            Map<String, List<AuthorizedSchemaSnapshot.Column>> columns = new LinkedHashMap<>();
            try (Connection connection = java.sql.DriverManager.getConnection(url, user, password)) {
                try (PreparedStatement ps = connection.prepareStatement(
                        "SELECT table_name, business_name, module_code FROM ai_data_table WHERE deleted=0 AND status=1 ORDER BY sort_order");
                     ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        String module = rs.getString(3);
                        if (!scope.admin() && !scope.modules().contains(module)) {
                            continue;
                        }
                        String table = rs.getString(1);
                        tables.add(new AuthorizedSchemaSnapshot.Table(table, rs.getString(2), module, false, "id"));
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
        } catch (Exception error) {
            throw new IllegalStateException("读取授权 Schema 快照失败", error);
        }
    }

    private void writeEvidence(Path dir, ObjectMapper mapper, Map<String, Object> fixedReplay,
                               Map<String, Object> realCatalog) throws Exception {
        ObjectMapper output = mapper.copy().enable(SerializationFeature.INDENT_OUTPUT);
        Files.writeString(dir.resolve("fixed-candidate-old-vs-new.json"), output.writeValueAsString(fixedReplay));
        Files.writeString(dir.resolve("real-catalog-55-evaluation.json"), output.writeValueAsString(realCatalog));
        StringBuilder md = new StringBuilder("# V1.3 真实指标评测记录\n\n");
        md.append("- 生成时间：").append(LocalDateTime.now()).append("\n\n");
        Map<String, Object> fixed = (Map<String, Object>) fixedReplay.get("summary");
        md.append("## 旧 15 题固定候选：旧 Reranker vs 新 Ollama 2B JSON 评分\n\n");
        md.append("- 回放说明：").append(fixed.get("replayMode")).append("\n");
        md.append("- 阈值：").append(fixed.get("threshold")).append("\n");
        md.append("- 旧评分命中：").append(fixed.get("oldCorrect")).append("/")
                .append(fixed.get("expectedTotal")).append("，误收 ")
                .append(fixed.get("oldFalsePositiveCount")).append("，完全匹配 ")
                .append(fixed.get("oldExactSetMatches")).append("，冷启动 ")
                .append(fixed.get("oldColdMillis")).append(" ms，热请求 ").append(fixed.get("oldMillis"))
                .append("\n");
        md.append("- 新评分命中：").append(fixed.get("newCorrect")).append("/")
                .append(fixed.get("expectedTotal")).append("，误收 ")
                .append(fixed.get("newFalsePositiveCount")).append("，完全匹配 ")
                .append(fixed.get("newExactSetMatches")).append("，冷启动 ")
                .append(fixed.get("newColdMillis")).append(" ms，热请求 ").append(fixed.get("newMillis"))
                .append("\n\n");
        md.append("## 真实 55 条目录（54 启用）全链路评测\n\n");
        md.append("- 题集说明：V01-V20 为主评测题并用于提示词迭代；H01-H10 为后补补充题，其中多项曾用于最终规则回归，不作为严格盲测。\n");
        Map<String, Object> real = (Map<String, Object>) realCatalog.get("summary");
        for (Map.Entry<String, Object> entry : real.entrySet()) {
            md.append("- ").append(entry.getKey()).append("：").append(entry.getValue()).append("\n");
        }
        md.append("\n### 逐题结果\n\n");
        md.append("| 题号 | 问题 | 期望ID | 注入ID | 命中 | 漏收 | 误收 | 总ms | 警告 |\n");
        md.append("|---|---|---|---|---|---|---|---:|---|\n");
        for (Map<String, Object> row : (List<Map<String, Object>>) realCatalog.get("cases")) {
            md.append("| ").append(row.get("id")).append(" | ").append(row.get("question"))
                    .append(" | ").append(row.get("expectedIds")).append(" | ")
                    .append(row.get("injectedIds")).append(" | ").append(row.get("injectedHit"))
                    .append(" | ").append(row.get("missedIds")).append(" | ")
                    .append(row.get("falsePositiveIds")).append(" | ").append(row.get("totalMillis"))
                    .append(" | ").append(row.get("warnings")).append(" |\n");
        }
        md.append("\n多轮：").append(realCatalog.get("multiTurn")).append("\n\n低权限：")
                .append(realCatalog.get("lowPermission")).append("\n");
        Files.writeString(dir.resolve("metric-v13-evaluation-summary.md"), md.toString());
    }

    private static List<RerankCandidate> oldCandidates(JsonNode node, Map<Long, AiMetric> rows) {
        List<RerankCandidate> docs = new ArrayList<>();
        for (JsonNode idNode : node.path("candidateIds")) {
            long id = idNode.asLong();
            AiMetric row = rows.get(id);
            if (row == null) {
                continue;
            }
            String content = row.getName() + "：" + row.getDescription();
            if (row.getKeywords() != null && !row.getKeywords().isEmpty()) {
                content += "。业务词：" + String.join("、", row.getKeywords().stream().limit(4).toList());
            }
            docs.add(new RerankCandidate(String.valueOf(id), content));
        }
        return docs;
    }

    private static List<RerankCandidate> newCandidates(JsonNode node, Map<Long, AiMetric> rows) {
        List<RerankCandidate> docs = new ArrayList<>();
        for (JsonNode idNode : node.path("candidateIds")) {
            long id = idNode.asLong();
            AiMetric row = rows.get(id);
            if (row != null) {
                docs.add(new RerankCandidate(String.valueOf(id),
                        "名称：" + row.getName() + "\n定义：" + row.getDescription()));
            }
        }
        return docs;
    }

    private static Set<Long> passedIds(RerankResult result, double threshold) {
        Set<Long> ids = new LinkedHashSet<>();
        for (RerankResult.RerankScore score : result.scores()) {
            if (score.score() >= threshold) {
                ids.add(Long.parseLong(score.id()));
            }
        }
        return ids;
    }

    private static Set<Long> longSet(JsonNode array) {
        Set<Long> result = new LinkedHashSet<>();
        for (JsonNode item : array) {
            result.add(item.asLong());
        }
        return result;
    }

    private static long timed(Runnable action) {
        long started = System.nanoTime();
        action.run();
        return (System.nanoTime() - started) / 1_000_000;
    }

    private static RerankResult timedResult(long[] elapsed, java.util.function.Supplier<RerankResult> action) {
        long started = System.nanoTime();
        RerankResult result = action.get();
        elapsed[0] = (System.nanoTime() - started) / 1_000_000;
        return result;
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

    private Path evidenceDir() {
        String configured = System.getenv().getOrDefault("ERP_METRIC_V13_EVIDENCE_DIR",
                "docs/testing/evidence/2026-12-28-erp-search-metric-v1.3");
        Path path = Path.of(configured);
        if (path.isAbsolute()) {
            return path;
        }
        return repoRoot().resolve(path);
    }

    private Path repoRoot() {
        Path current = Path.of("").toAbsolutePath();
        while (current != null && !Files.exists(current.resolve("docs"))) {
            current = current.getParent();
        }
        return current == null ? Path.of("").toAbsolutePath() : current;
    }

    private static final class ServiceHolder {
        MetricKnowledgeService service;
    }
}
