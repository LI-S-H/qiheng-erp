package com.qiheng.erp.ai.capability.knowledge.process;

import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.search.ExactSearchRequest;
import com.qiheng.erp.search.KeywordSearchRequest;
import com.qiheng.erp.search.SearchFilters;
import com.qiheng.erp.search.SearchScope;
import com.qiheng.erp.search.SearchService;
import com.qiheng.erp.search.domain.EmbeddingService;
import com.qiheng.erp.search.domain.VectorSearchRequest;
import com.qiheng.erp.search.domain.VectorSearchService;
import com.qiheng.erp.search.fusion.RrfFusion;
import com.qiheng.erp.search.model.MultiSearchResult;
import com.qiheng.erp.search.model.SearchHit;
import com.qiheng.erp.search.model.SearchRequestSpec;
import com.qiheng.erp.search.model.SearchResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/**
 * 流程知识通过原文和改写各查询 BM25 与向量，工具显式指定名称时额外查询名称和别名。
 * 加权 RRF 融合后结合精确命中、向量相似度和 BM25 名称/别名覆盖做相关性过滤，再按五档综合分截取前 K 条。
 */
public final class ProcessRetrievalService {

    private static final Logger log = LoggerFactory.getLogger(ProcessRetrievalService.class);
    public static final String RAW_BM25 = "RAW_BM25";
    public static final String REWRITE_BM25 = "REWRITE_BM25";
    public static final String RAW_VECTOR = "RAW_VECTOR";
    public static final String REWRITE_VECTOR = "REWRITE_VECTOR";
    public static final String EXACT_NAME = "EXACT_NAME";
    private static final List<String> SOURCE_FIELDS = List.of("id", "knowledgeType", "name", "aliases",
            "description", "version", "status");

    private final AiProcessKnowledgeProperties properties;
    private final SearchService searchService;
    private final VectorSearchService vectorSearchService;
    private final EmbeddingService embeddingService;
    private final ProcessRerankService reranker;

    public ProcessRetrievalService(AiProcessKnowledgeProperties properties, SearchService searchService,
                                   VectorSearchService vectorSearchService, EmbeddingService embeddingService) {
        this(properties, searchService, vectorSearchService, embeddingService, new ProcessRerankService(properties));
    }

    ProcessRetrievalService(AiProcessKnowledgeProperties properties, SearchService searchService,
                            VectorSearchService vectorSearchService, EmbeddingService embeddingService,
                            ProcessRerankService reranker) {
        this.reranker = reranker;
        this.properties = properties;
        this.searchService = searchService;
        this.vectorSearchService = vectorSearchService;
        this.embeddingService = embeddingService;
    }

    /**
     * 执行一次流程检索。
     *
     * @param decision        流程判断与改写结果
     * @param question        当前用户原始问题
     * @param trigger         触发源（user_turn/tool）
     * @param visibleVersions 当前智能体实际可见的流程知识 ID 与版本
     */
    public ProcessRetrievalResult retrieve(ProcessQueryDecision decision, String question, String trigger,
                                           Map<Long, Integer> visibleVersions) {
        return retrieve(decision, question, trigger, visibleVersions, null);
    }

    /** 在整体准备预算内执行检索；超时后所有剩余阶段快速降级，不再发起新的 ES/模型调用。 */
    public ProcessRetrievalResult retrieve(ProcessQueryDecision decision, String question, String trigger,
                                           Map<Long, Integer> visibleVersions, ProcessPrepareDeadline deadline) {
        long started = System.nanoTime();
        String rawQuery = question == null ? "" : question.strip();
        if (deadline != null && deadline.expired()) {
            List<String> timeoutWarnings = List.of("流程检索整体预算已耗尽");
            ProcessRetrievalTrace trace = new ProcessRetrievalTrace(trigger, rawQuery,
                    decision == null ? null : decision.rewrittenQuery(), true,
                    decision != null && decision.degraded(), "准备整体预算已耗尽",
                    decision == null ? 0 : decision.historyTurns(),
                    decision == null ? List.of() : decision.processNames(),
                    decision == null ? List.of() : decision.operationNames(), List.of(), List.of(), List.of(),
                    List.of(), timeoutWarnings, 0, elapsed(started), true);
            return new ProcessRetrievalResult(List.of(), List.of(), timeoutWarnings, true, trace);
        }
        if (decision == null || !decision.needRetrieval()) {
            ProcessRetrievalTrace trace = new ProcessRetrievalTrace(trigger, rawQuery,
                    decision == null ? null : decision.rewrittenQuery(), false,
                    decision != null && decision.degraded(), decision == null ? null : decision.error(),
                    decision == null ? 0 : decision.historyTurns(),
                    decision == null ? List.of() : decision.processNames(),
                    decision == null ? List.of() : decision.operationNames(),
                    List.of(), List.of(), List.of(), List.of(), List.of(), 0, elapsed(started), false);
            return new ProcessRetrievalResult(List.of(), List.of(), List.of(), false, trace);
        }
        String rewriteQuery = decision.rewrittenQuery();
        boolean hasRewrite = rewriteQuery != null && !rewriteQuery.isBlank()
                && !normalize(rewriteQuery).equals(normalize(rawQuery));
        List<String> warnings = new ArrayList<>();
        if (decision.degraded() && decision.error() != null) {
            warnings.add("流程判断改写降级：" + decision.error());
        }
        Map<String, RouteOutcome> outcomes = new LinkedHashMap<>();
        List<String> requested = new ArrayList<>();
        requested.add(RAW_BM25);
        if (hasRewrite) {
            requested.add(REWRITE_BM25);
        }
        requested.add(RAW_VECTOR);
        if (hasRewrite) {
            requested.add(REWRITE_VECTOR);
        }
        List<String> exactNames = decision.exactNames();
        boolean hasExact = !exactNames.isEmpty();
        if (hasExact) {
            requested.add(EXACT_NAME);
        }
        retrievalKeywordRoutes(rawQuery, rewriteQuery, hasRewrite, exactNames, hasExact, outcomes, warnings,
                deadline);
        retrievalVectorRoutes(rawQuery, rewriteQuery, hasRewrite, outcomes, warnings, deadline);
        long retrievalMillis = elapsed(started);

        Map<String, Double> weights = new LinkedHashMap<>();
        List<ProcessRetrievalTrace.RouteTrace> routeTraces = new ArrayList<>();
        Map<Long, MutableCandidate> merged = new LinkedHashMap<>();
        for (String source : requested) {
            RouteOutcome outcome = outcomes.get(source);
            if (outcome == null) {
                continue;
            }
            List<ProcessRetrievalTrace.HitTrace> hitTraces = new ArrayList<>();
            for (RouteHit hit : outcome.hits()) {
                hitTraces.add(new ProcessRetrievalTrace.HitTrace(hit.id(), hit.rank(), hit.score(), hit.version()));
                if (!outcome.failed()) {
                    merged.computeIfAbsent(hit.id(), MutableCandidate::new).apply(hit);
                }
            }
            routeTraces.add(new ProcessRetrievalTrace.RouteTrace(source, outcome.failed(), outcome.error(),
                    outcome.tookMillis(), hitTraces));
            if (outcome.failed()) {
                warnings.add("流程检索单路降级：" + source + " " + outcome.error());
            } else {
                weights.put(source, weightOf(source));
            }
        }
        double totalWeight = weights.values().stream().mapToDouble(Double::doubleValue).sum();
        if (totalWeight <= 0) {
            warnings.add("操作流程知识检索服务暂不可用，本轮未新增流程知识");
            ProcessRetrievalTrace trace = trace(trigger, rawQuery, rewriteQuery, decision, routeTraces, List.of(),
                    List.of(), List.of(), warnings, retrievalMillis, started, true);
            return new ProcessRetrievalResult(List.of(), List.of(), List.copyOf(warnings), true, trace);
        }
        Map<Long, Integer> visible = visibleVersions == null ? Map.of() : visibleVersions;
        List<Long> rehitIds = new ArrayList<>();
        List<MutableCandidate> ranked = new ArrayList<>(merged.values());
        for (MutableCandidate candidate : ranked) {
            candidate.retrievalScore = RrfFusion.score(properties.fusion().k(), weights, candidate.ranksByRoute);
        }
        ranked.sort(Comparator.comparingDouble((MutableCandidate candidate) -> candidate.retrievalScore)
                .reversed()
                .thenComparingInt(candidate -> candidate.bestRank)
                .thenComparingLong(candidate -> candidate.id));
        double maxBm25 = ranked.stream().mapToDouble(candidate -> candidate.bestBm25Score == null ? 0.0
                : candidate.bestBm25Score).max().orElse(0.0);
        String overlapQuery = hasRewrite ? rewriteQuery : rawQuery;
        List<ProcessRetrievedCandidate> passed = new ArrayList<>();
        List<ProcessRetrievalTrace.CandidateTrace> candidateTraces = new ArrayList<>();
        var fusion = properties.fusion();
        List<ProcessRerankService.Candidate> pool = new ArrayList<>();
        for (MutableCandidate candidate : ranked) {
            candidate.rejection = relevanceRejection(candidate, maxBm25, overlapQuery, exactNames);
            if (candidate.rejection != null) {
                continue;
            }
            if (pool.size() >= fusion.candidateLimit()) {
                candidate.rejection = "OUTSIDE_RERANK_POOL";
                continue;
            }
            pool.add(new ProcessRerankService.Candidate(candidate.id, candidate.name, candidate.knowledgeType,
                    candidate.description));
        }
        Map<Long, Double> scores;
        boolean unavailable = false;
        try {
            scores = reranker.score(rawQuery, hasRewrite ? rewriteQuery.strip() : "", pool, deadline);
        } catch (RuntimeException error) {
            unavailable = true;
            scores = Map.of();
            warnings.add("流程评分暂不可用，本轮未新增流程知识");
            log.warn("流程评分失败 type={}", error.getClass().getSimpleName());
        }
        selectCandidates(ranked, scores, visible, rehitIds, passed);
        for (MutableCandidate candidate : ranked) {
            candidateTraces.add(new ProcessRetrievalTrace.CandidateTrace(candidate.id, candidate.knowledgeType,
                    candidate.name, candidate.version, candidate.provenances, candidate.retrievalScore,
                    candidate.rejection == null, candidate.exactHit, candidate.maxVectorScore,
                    candidate.bestBm25Score, candidate.rejection, candidate.modelScore, candidate.finalScore));
        }
        List<Long> passedIds = passed.stream().map(ProcessRetrievedCandidate::id).toList();
        ProcessRetrievalTrace trace = trace(trigger, rawQuery, rewriteQuery, decision, routeTraces,
                candidateTraces, List.copyOf(rehitIds), passedIds, warnings, retrievalMillis, started, unavailable);
        log.info("流程检索完成 trigger={} routes={} merged={} rehit={} passed={} elapsedMs={}", trigger,
                routeTraces.size(), merged.size(), rehitIds.size(), passedIds.size(), elapsed(started));
        return new ProcessRetrievalResult(passed, List.copyOf(rehitIds), List.copyOf(warnings), unavailable, trace);
    }

    /** 先按综合分占位，再按当前可见版本去重。重命中不能让低分候选递补。 */
    private void selectCandidates(List<MutableCandidate> ranked, Map<Long, Double> scores,
                                  Map<Long, Integer> visible, List<Long> rehitIds,
                                  List<ProcessRetrievedCandidate> passed) {
        var fusion = properties.fusion();
        List<MutableCandidate> qualified = new ArrayList<>();
        for (MutableCandidate candidate : ranked) {
            if (candidate.rejection != null) {
                continue;
            }
            candidate.modelScore = scores.get(candidate.id);
            if (candidate.modelScore == null) {
                candidate.rejection = "RERANK_FAILED";
                continue;
            }
            candidate.finalScore = fusion.retrievalWeight() * candidate.retrievalScore
                    + (1.0 - fusion.retrievalWeight()) * candidate.modelScore;
            if (candidate.finalScore < fusion.threshold()) {
                candidate.rejection = "BELOW_ABSOLUTE_THRESHOLD";
            } else {
                qualified.add(candidate);
            }
        }
        qualified.sort(Comparator.comparingDouble((MutableCandidate candidate) -> candidate.finalScore)
                .reversed().thenComparingLong(candidate -> candidate.id));
        int selected = 0;
        for (MutableCandidate candidate : qualified) {
            if (++selected > fusion.finalTopK()) {
                candidate.rejection = "OUTSIDE_TOP_K";
            } else if (Integer.valueOf(candidate.version).equals(visible.get(candidate.id))) {
                candidate.rejection = "ALREADY_PRESENT";
                rehitIds.add(candidate.id);
            } else {
                passed.add(new ProcessRetrievedCandidate(candidate.id, candidate.knowledgeType, candidate.name,
                        candidate.aliases, candidate.description, candidate.version, candidate.retrievalScore,
                        candidate.provenances, candidate.exactHit, candidate.maxVectorScore,
                        candidate.bestBm25Score));
            }
        }
    }

    private void retrievalKeywordRoutes(String rawQuery, String rewriteQuery, boolean hasRewrite,
                                        List<String> exactNames, boolean hasExact,
                                        Map<String, RouteOutcome> outcomes, List<String> warnings,
                                        ProcessPrepareDeadline deadline) {
        List<SearchRequestSpec> requests = new ArrayList<>();
        List<String> sources = new ArrayList<>();
        long routeTimeout = routeTimeoutMillis(deadline);
        requests.add(bm25Request(rawQuery, routeTimeout));
        sources.add(RAW_BM25);
        if (hasRewrite) {
            requests.add(bm25Request(rewriteQuery.strip(), routeTimeout));
            sources.add(REWRITE_BM25);
        }
        if (hasExact) {
            requests.add(ExactSearchRequest.builder().index(properties.indexName())
                    .fields("name.keyword", "aliases.keyword").values(exactNames)
                    .filter(SearchFilters.eq("status", 1)).sourceFields(SOURCE_FIELDS)
                    .topK(properties.retrieval().topKPerRoute())
                    .timeoutMillis(routeTimeout).build());
            sources.add(EXACT_NAME);
        }
        if (deadline != null && deadline.expired()) {
            for (String source : sources) {
                outcomes.put(source, RouteOutcome.failed(source, "TIMEOUT: 准备整体预算已耗尽", 0));
            }
            return;
        }
        try {
            MultiSearchResult<Map> batch = searchService.multiSearch(requests, SearchScope.unrestricted(),
                    Map.class);
            Map<Integer, MultiSearchResult.Route<Map>> byIndex = new LinkedHashMap<>();
            for (var route : batch.routes()) {
                byIndex.put(route.index(), route);
            }
            for (int index = 0; index < sources.size(); index++) {
                String source = sources.get(index);
                var route = byIndex.get(index);
                if (route == null) {
                    outcomes.put(source, RouteOutcome.failed(source, "批量检索缺少该路响应", batch.tookMillis()));
                } else if (route.failed()) {
                    outcomes.put(source, RouteOutcome.failed(source, route.error(), batch.tookMillis()));
                } else {
                    outcomes.put(source, parseRoute(source, route.result(), batch.tookMillis(), warnings));
                }
            }
        } catch (RuntimeException error) {
            String reason = error.getClass().getSimpleName() + ": " + safeMessage(error);
            for (String source : sources) {
                outcomes.put(source, RouteOutcome.failed(source, reason, 0));
            }
        }
    }

    private void retrievalVectorRoutes(String rawQuery, String rewriteQuery, boolean hasRewrite,
                                       Map<String, RouteOutcome> outcomes, List<String> warnings,
                                       ProcessPrepareDeadline deadline) {
        List<String> queries = new ArrayList<>();
        queries.add(rawQuery);
        if (hasRewrite) {
            queries.add(rewriteQuery.strip());
        }
        List<float[]> encoded = null;
        String embeddingError = null;
        if (deadline != null && deadline.expired()) {
            embeddingError = "TIMEOUT: 准备整体预算已耗尽";
        } else {
            try {
                encoded = embedWithinDeadline(queries, deadline);
                if (encoded == null || encoded.size() != queries.size()) {
                    embeddingError = "向量条数不一致";
                    encoded = null;
                }
            } catch (RuntimeException error) {
                embeddingError = error.getClass().getSimpleName() + ": " + safeMessage(error);
            }
        }
        for (int index = 0; index < queries.size(); index++) {
            String source = index == 0 ? RAW_VECTOR : REWRITE_VECTOR;
            if (encoded == null) {
                outcomes.put(source, RouteOutcome.failed(source, embeddingError, 0));
                continue;
            }
            if (deadline != null && deadline.expired()) {
                outcomes.put(source, RouteOutcome.failed(source, "TIMEOUT: 准备整体预算已耗尽", 0));
                continue;
            }
            long routeTimeout = routeTimeoutMillis(deadline);
            long routeStarted = System.nanoTime();
            try {
                List<Float> vector = toFloats(encoded.get(index));
                SearchResult<Map> result = vectorSearchService.vectorSearch(new VectorSearchRequest(
                        properties.indexName(), vector, properties.retrieval().topKPerRoute(),
                        properties.retrieval().numCandidates(), List.of(SearchFilters.eq("status", 1)),
                        SOURCE_FIELDS, routeTimeout), SearchScope.unrestricted(), Map.class);
                outcomes.put(source, parseRoute(source, result, elapsed(routeStarted), warnings));
            } catch (RuntimeException error) {
                outcomes.put(source, RouteOutcome.failed(source,
                        error.getClass().getSimpleName() + ": " + safeMessage(error), elapsed(routeStarted)));
            }
        }
    }

    /** 向量编码在剩余整体预算内执行；超时或中断立即取消并释放本地 GPU 排队/许可。 */
    private List<float[]> embedWithinDeadline(List<String> queries, ProcessPrepareDeadline deadline) {
        if (deadline == null) {
            return embeddingService.embed(queries);
        }
        long remainingNanos = deadline.remainingNanos();
        if (remainingNanos <= 0) {
            throw new IllegalStateException("TIMEOUT: 准备整体预算已耗尽");
        }
        ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
        Future<List<float[]>> future = executor.submit(() -> embeddingService.embed(queries));
        try {
            return future.get(remainingNanos, TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            future.cancel(true);
            throw new IllegalStateException("TIMEOUT: 准备整体预算已耗尽", error);
        } catch (InterruptedException error) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new IllegalStateException("向量调用被中断", error);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IllegalStateException(cause == null ? "向量调用失败" : cause.getMessage(), cause);
        } finally {
            executor.shutdownNow();
        }
    }

    private long routeTimeoutMillis(ProcessPrepareDeadline deadline) {
        long configured = properties.retrieval().timeoutMs();
        if (deadline == null) {
            return configured;
        }
        return Math.max(1L, Math.min(configured, deadline.remainingMillis()));
    }

    private KeywordSearchRequest bm25Request(String query, long timeoutMillis) {
        var builder = KeywordSearchRequest.builder().index(properties.indexName())
                .query(query == null ? "" : query.strip())
                .filter(SearchFilters.eq("status", 1))
                .sourceFields(SOURCE_FIELDS).topK(properties.retrieval().topKPerRoute())
                .timeoutMillis(timeoutMillis);
        if (properties.retrieval().nameWeight() > 0) {
            builder.field("name", properties.retrieval().nameWeight());
        }
        if (properties.retrieval().aliasWeight() > 0) {
            builder.field("aliases", properties.retrieval().aliasWeight());
        }
        if (properties.retrieval().descriptionWeight() > 0) {
            builder.field("description", properties.retrieval().descriptionWeight());
        }
        return builder.build();
    }

    private RouteOutcome parseRoute(String source, SearchResult<Map> result, long tookMillis, List<String> warnings) {
        if (result == null) {
            return RouteOutcome.failed(source, "检索结果为空", tookMillis);
        }
        List<RouteHit> hits = new ArrayList<>();
        for (SearchHit<Map> hit : result.hits()) {
            RouteHit parsed = parseHit(hit, source);
            if (parsed == null) {
                warnings.add("流程检索命中字段非法，已跳过：" + source + "/" + hit.id());
            } else {
                hits.add(parsed);
            }
        }
        return new RouteOutcome(source, false, null, tookMillis, List.copyOf(hits));
    }

    private RouteHit parseHit(SearchHit<Map> hit, String routeSource) {
        if (hit == null || hit.source() == null) {
            return null;
        }
        Map<?, ?> source = hit.source();
        Long id = longValue(source.get("id"));
        if (id == null) {
            id = parseLong(hit.id());
        }
        if (id == null || !String.valueOf(id).equals(hit.id())) {
            return null;
        }
        String knowledgeType = source.get("knowledgeType") == null ? null
                : String.valueOf(source.get("knowledgeType"));
        String name = source.get("name") == null ? null : String.valueOf(source.get("name"));
        String description = source.get("description") == null ? null : String.valueOf(source.get("description"));
        Integer version = intValue(source.get("version"));
        Integer status = intValue(source.get("status"));
        List<String> aliases = new ArrayList<>();
        if (source.get("aliases") instanceof List<?> list) {
            for (Object item : list) {
                if (item != null) {
                    aliases.add(String.valueOf(item));
                }
            }
        }
        if (knowledgeType == null || name == null || name.isBlank() || description == null
                || version == null || version < 1 || status == null || status != 1) {
            return null;
        }
        return new RouteHit(routeSource, id, knowledgeType, name, List.copyOf(aliases), description, version,
                hit.rank(), hit.score());
    }

    /** 相关性过滤：精确命中、向量相似度达阈值、或 BM25 名称/别名命中且有词面重叠。 */
    private String relevanceRejection(MutableCandidate candidate, double maxBm25, String query,
                                      List<String> exactNames) {
        if (candidate.exactHit) {
            return null;
        }
        double minVector = properties.fusion().minVectorScore();
        if (candidate.maxVectorScore != null && candidate.maxVectorScore >= minVector) {
            return null;
        }
        double relative = properties.fusion().minBm25RelativeScore();
        if (candidate.bestBm25Score != null && candidate.bestBm25Score > 0 && maxBm25 > 0
                && candidate.bestBm25Score >= maxBm25 * relative
                && hasNameOverlap(candidate, query, exactNames)) {
            return null;
        }
        return "NO_RELEVANCE_SIGNAL";
    }

    private boolean hasNameOverlap(MutableCandidate candidate, String query, List<String> exactNames) {
        String nameText = normalizeName(candidate.name);
        for (String exact : exactNames) {
            String normalized = normalizeName(exact);
            if (!normalized.isEmpty() && (nameText.contains(normalized) || normalized.contains(nameText))) {
                return true;
            }
        }
        String candidateText = nameText + " " + normalizeName(String.join(" ", candidate.aliases));
        String normalizedQuery = normalizeName(query);
        if (normalizedQuery.isEmpty() || candidateText.isBlank()) {
            return false;
        }
        // 完整名称包含通常足够可信；仅靠单个二字片段（如“销售”）容易把不同业务误判为相关，
        // 因此至少需要两个不同的二字片段重叠，除非查询本身只有两个字。
        if (candidateText.contains(normalizedQuery) || normalizedQuery.contains(nameText)
                && nameText.length() >= 2) {
            return true;
        }
        for (String alias : candidate.aliases) {
            String normalizedAlias = normalizeName(alias);
            if (normalizedAlias.length() >= 2 && normalizedQuery.contains(normalizedAlias)) {
                return true;
            }
        }
        int overlap = 0;
        for (String bigram : bigrams(normalizedQuery)) {
            if (candidateText.contains(bigram)) {
                overlap++;
            }
        }
        return normalizedQuery.length() <= 2 ? overlap >= 1 : overlap >= 2;
    }

    private Set<String> bigrams(String text) {
        Set<String> result = new LinkedHashSet<>();
        for (int index = 0; index + 1 < text.length(); index++) {
            String pair = text.substring(index, index + 2);
            if (!pair.isBlank()) {
                result.add(pair);
            }
        }
        return result;
    }

    private String normalizeName(String text) {
        if (text == null) {
            return "";
        }
        return text.toLowerCase(Locale.ROOT).replaceAll("[\\s\\p{Punct}，。；：！？、（）()【】\\[\\]]+", "");
    }

    private double weightOf(String source) {
        return switch (source) {
            case RAW_BM25 -> properties.fusion().rawBm25();
            case REWRITE_BM25 -> properties.fusion().rewriteBm25();
            case RAW_VECTOR -> properties.fusion().rawVector();
            case REWRITE_VECTOR -> properties.fusion().rewriteVector();
            case EXACT_NAME -> properties.fusion().exact();
            default -> 0;
        };
    }

    private ProcessRetrievalTrace trace(String trigger, String rawQuery, String rewriteQuery,
                                        ProcessQueryDecision decision, List<ProcessRetrievalTrace.RouteTrace> routes,
                                        List<ProcessRetrievalTrace.CandidateTrace> candidates, List<Long> rehitIds,
                                        List<Long> passedIds, List<String> warnings, long retrievalMillis,
                                        long started, boolean unavailable) {
        return new ProcessRetrievalTrace(trigger, rawQuery, rewriteQuery, decision.needRetrieval(),
                decision.degraded(), decision.error(), decision.historyTurns(), decision.processNames(),
                decision.operationNames(), routes, candidates, rehitIds, passedIds, warnings, retrievalMillis,
                elapsed(started), unavailable);
    }

    private static List<Float> toFloats(float[] vector) {
        List<Float> values = new ArrayList<>(vector.length);
        for (float value : vector) {
            values.add(value);
        }
        return values;
    }

    private static String normalize(String text) {
        return text == null ? "" : text.strip().replaceAll("\\s+", " ");
    }

    private static Long longValue(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return parseLong(value == null ? null : String.valueOf(value));
    }

    private static Integer intValue(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }

    private static Long parseLong(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName()
                : message.length() > 200 ? message.substring(0, 200) : message;
    }

    private record RouteOutcome(String source, boolean failed, String error, long tookMillis, List<RouteHit> hits) {
        private static RouteOutcome failed(String source, String error, long tookMillis) {
            return new RouteOutcome(source, true, error == null ? "unknown" : error, tookMillis, List.of());
        }
    }

    private record RouteHit(String source, long id, String knowledgeType, String name, List<String> aliases,
                            String description, int version, int rank, Double score) {
    }

    private static final class MutableCandidate {
        private final long id;
        private String knowledgeType = "";
        private String name = "";
        private List<String> aliases = List.of();
        private String description = "";
        private int version;
        private final Map<String, Integer> ranksByRoute = new LinkedHashMap<>();
        private final List<ProcessRetrievalTrace.Provenance> provenances = new ArrayList<>();
        private int bestRank = Integer.MAX_VALUE;
        private double retrievalScore;
        private Double modelScore;
        private Double finalScore;
        private String rejection;
        private boolean exactHit;
        private Double maxVectorScore;
        private Double bestBm25Score;

        private MutableCandidate(long id) {
            this.id = id;
        }

        private void apply(RouteHit hit) {
            if (version == 0) {
                knowledgeType = hit.knowledgeType();
                name = hit.name();
                aliases = hit.aliases();
                description = hit.description();
                version = hit.version();
            }
            ranksByRoute.merge(hit.source(), hit.rank(), Math::min);
            bestRank = Math.min(bestRank, hit.rank());
            provenances.add(new ProcessRetrievalTrace.Provenance(hit.source(), hit.rank(), hit.score()));
            if (EXACT_NAME.equals(hit.source())) {
                exactHit = true;
            } else if (RAW_VECTOR.equals(hit.source()) || REWRITE_VECTOR.equals(hit.source())) {
                if (hit.score() != null && (maxVectorScore == null || hit.score() > maxVectorScore)) {
                    maxVectorScore = hit.score();
                }
            } else if (hit.score() != null) {
                if (bestBm25Score == null || hit.score() > bestBm25Score) {
                    bestBm25Score = hit.score();
                }
            }
        }
    }

}
