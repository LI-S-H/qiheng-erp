package com.qiheng.erp.ai.capability.knowledge.domain;

import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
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

import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 领域知识四路检索、RRF 初排、去重、分批评分和综合门槛过滤。
 *
 * <p>领域知识为跨模块共享业务知识，不附加数据模块过滤；状态过滤始终限定启用文档。
 * 检索与评分只返回结构化候选和轨迹，不修改会话 Map 或 Redis。</p>
 */
public final class DomainRetrievalService {

    private static final Logger log = LoggerFactory.getLogger(DomainRetrievalService.class);
    private static final String RAW_BM25 = "RAW_BM25";
    private static final String RAW_VECTOR = "RAW_VECTOR";
    private static final String REWRITE_BM25 = "REWRITE_BM25";
    private static final String REWRITE_VECTOR = "REWRITE_VECTOR";
    private static final List<String> SOURCE_FIELDS = List.of("chunkId", "documentId", "parentId", "content",
            "contentHash", "domain", "status", "embeddingModel");

    private final AiDomainKnowledgeProperties properties;
    private final SearchService searchService;
    private final VectorSearchService vectorSearchService;
    private final EmbeddingService embeddingService;
    private final DomainRerankService rerankService;

    public DomainRetrievalService(AiDomainKnowledgeProperties properties, SearchService searchService,
                                  VectorSearchService vectorSearchService, EmbeddingService embeddingService,
                                  DomainRerankService rerankService) {
        this.properties = properties;
        this.searchService = searchService;
        this.vectorSearchService = vectorSearchService;
        this.embeddingService = embeddingService;
        this.rerankService = rerankService;
    }

    /**
     * 执行一次领域检索。
     *
     * @param decision       领域判断与改写结果
     * @param question       当前用户原始问题
     * @param trigger        触发源（user_turn/tool）
     * @param knownIds       当前会话 Map 中仍有效的块 ID 和父块 ID，用于重命中判断
     * @param historyTurns   本次判断携带的历史轮数
     * @param knownTopicCount 已有主题数量
     * @return 结构化通过候选、重命中 ID 与轨迹
     */
    public DomainRetrievalResult retrieve(DomainQueryDecision decision, String question, String trigger,
                                          Set<Long> knownIds, int historyTurns, int knownTopicCount) {
        Map<Long, DomainBlockReference> refs = new LinkedHashMap<>();
        if (knownIds != null) {
            for (Long id : knownIds) {
                if (id != null) {
                    refs.put(id, new DomainBlockReference(0, 0, null));
                }
            }
        }
        return retrieveByVisibleRefs(decision, question, trigger, refs, historyTurns, knownTopicCount);
    }

    /**
     * 使用当前智能体可见正文的文档/版本/Hash 去重；同 ID 但 Hash 变化视为新知识。
     */
    public DomainRetrievalResult retrieveByVisibleRefs(DomainQueryDecision decision, String question,
                                                        String trigger, Map<Long, DomainBlockReference> knownRefs,
                                                        int historyTurns, int knownTopicCount) {
        long started = System.nanoTime();
        String rawQuery = question == null ? "" : question.strip();
        if (decision == null || !decision.needRetrieval()) {
            DomainRetrievalTrace trace = new DomainRetrievalTrace(trigger, rawQuery,
                    decision == null ? null : decision.rewrittenQuery(), false,
                    decision != null && decision.degraded(), decision == null ? null : decision.error(),
                    historyTurns, knownTopicCount, List.of(), List.of(), List.of(), properties.fusion().threshold(),
                    List.of(), List.of(), List.of(), properties.llm().model(), false, false, false,
                    List.of(), 0, 0, elapsed(started));
            return new DomainRetrievalResult(List.of(), List.of(), List.of(), trace, false, false, false, List.of());
        }
        String rewriteQuery = decision.rewrittenQuery();
        boolean hasRewrite = rewriteQuery != null && !rewriteQuery.isBlank()
                && !normalize(rewriteQuery).equals(normalize(rawQuery));
        List<String> requestedRoutes = new ArrayList<>();
        requestedRoutes.add(RAW_BM25);
        requestedRoutes.add(RAW_VECTOR);
        if (hasRewrite) {
            requestedRoutes.add(REWRITE_BM25);
            requestedRoutes.add(REWRITE_VECTOR);
        }
        List<String> warnings = new ArrayList<>();
        if (decision.degraded() && decision.error() != null) {
            warnings.add("领域判断改写降级：" + decision.error());
        }
        long retrievalStarted = System.nanoTime();
        Map<String, RouteOutcome> routeOutcomes = new LinkedHashMap<>();

        // BM25 两路共用一次 _msearch；每路错误单独记录。
        List<SearchRequestSpec> keywordRequests = new ArrayList<>();
        List<String> keywordSources = new ArrayList<>();
        keywordRequests.add(keywordRequest(rawQuery));
        keywordSources.add(RAW_BM25);
        if (hasRewrite) {
            keywordRequests.add(keywordRequest(rewriteQuery.strip()));
            keywordSources.add(REWRITE_BM25);
        }
        try {
            MultiSearchResult<Map> batch = searchService.multiSearch(keywordRequests, SearchScope.unrestricted(),
                    Map.class);
            Map<Integer, MultiSearchResult.Route<Map>> byIndex = new LinkedHashMap<>();
            for (var route : batch.routes()) {
                byIndex.put(route.index(), route);
            }
            for (int index = 0; index < keywordSources.size(); index++) {
                String source = keywordSources.get(index);
                var route = byIndex.get(index);
                if (route == null) {
                    routeOutcomes.put(source, RouteOutcome.failed(source, "批量检索缺失该路结果",
                            batch.tookMillis()));
                } else if (route.failed()) {
                    routeOutcomes.put(source, RouteOutcome.failed(source, route.error(), batch.tookMillis()));
                } else {
                    routeOutcomes.put(source, parseRoute(source, route.result(), batch.tookMillis(), warnings));
                }
            }
        } catch (RuntimeException error) {
            for (String source : keywordSources) {
                routeOutcomes.put(source, RouteOutcome.failed(source,
                        error.getClass().getSimpleName() + ": " + safeMessage(error), 0));
            }
        }

        // 向量两路可合批编码；编码失败只降级向量路，不影响 BM25。
        List<String> vectorQueries = new ArrayList<>();
        vectorQueries.add(rawQuery);
        if (hasRewrite) {
            vectorQueries.add(rewriteQuery.strip());
        }
        List<float[]> encoded = null;
        String embeddingError = null;
        try {
            encoded = embeddingService.embed(vectorQueries);
            if (encoded == null || encoded.size() != vectorQueries.size()) {
                embeddingError = "向量条数不一致";
                encoded = null;
            }
        } catch (RuntimeException error) {
            embeddingError = error.getClass().getSimpleName() + ": " + safeMessage(error);
        }
        for (int index = 0; index < vectorQueries.size(); index++) {
            String source = index == 0 ? RAW_VECTOR : REWRITE_VECTOR;
            if (encoded == null) {
                routeOutcomes.put(source, RouteOutcome.failed(source, embeddingError, 0));
                continue;
            }
            long routeStarted = System.nanoTime();
            try {
                List<Float> vector = toFloats(encoded.get(index));
                SearchResult<Map> result = vectorSearchService.vectorSearch(new VectorSearchRequest(
                        properties.indexName(), vector, properties.retrieval().topKPerRoute(),
                        properties.retrieval().numCandidates(),
                        List.of(SearchFilters.eq("status", 1)), SOURCE_FIELDS,
                        (long) properties.retrieval().timeoutMs()), SearchScope.unrestricted(), Map.class);
                routeOutcomes.put(source, parseRoute(source, result, elapsed(routeStarted), warnings));
            } catch (RuntimeException error) {
                routeOutcomes.put(source, RouteOutcome.failed(source,
                        error.getClass().getSimpleName() + ": " + safeMessage(error), elapsed(routeStarted)));
            }
        }
        long retrievalMillis = elapsed(retrievalStarted);

        // 合并多路结果，保留每路最佳原始排名和分数。
        Map<Long, MutableCandidate> merged = new LinkedHashMap<>();
        List<DomainRetrievalTrace.RouteTrace> routeTraces = new ArrayList<>();
        Map<String, Double> routeWeights = new LinkedHashMap<>();
        for (String source : requestedRoutes) {
            RouteOutcome outcome = routeOutcomes.get(source);
            if (outcome == null) {
                continue;
            }
            List<DomainRetrievalTrace.HitTrace> hitTraces = new ArrayList<>();
            for (RouteHit hit : outcome.hits()) {
                hitTraces.add(new DomainRetrievalTrace.HitTrace(hit.chunkId(), hit.rank(), hit.score(),
                        hit.documentId(), hit.parentId(), hit.contentHash()));
                if (!outcome.failed()) {
                    MutableCandidate candidate = merged.computeIfAbsent(hit.chunkId(), MutableCandidate::new);
                    candidate.apply(hit);
                }
            }
            routeTraces.add(new DomainRetrievalTrace.RouteTrace(source, outcome.failed(), outcome.error(),
                    outcome.tookMillis(), hitTraces));
            if (outcome.failed()) {
                warnings.add("领域检索单路降级：" + source + " " + outcome.error());
            } else {
                routeWeights.put(source, weightOf(source));
            }
        }
        List<Long> rehitIds = new ArrayList<>();
        Map<Long, DomainBlockReference> known = knownRefs == null ? Map.of() : knownRefs;
        List<MutableCandidate> ranked = new ArrayList<>(merged.values());
        boolean allRoutesFailed = routeWeights.values().stream().mapToDouble(Double::doubleValue).sum() <= 0;
        if (allRoutesFailed) {
            warnings.add("领域知识检索服务暂不可用，本轮未新增领域知识");
            DomainRetrievalTrace trace = trace(trigger, rawQuery, rewriteQuery, decision, historyTurns,
                    knownTopicCount, routeTraces, List.of(), List.of(), rehitIds, List.of(), List.of(),
                    properties.llm().model(), true, false, false, warnings, retrievalMillis, 0, elapsed(started));
            return new DomainRetrievalResult(List.of(), List.copyOf(rehitIds), List.of(), trace, true,
                    false, false, List.copyOf(warnings));
        }
        for (MutableCandidate candidate : ranked) {
            candidate.retrievalScore = RrfFusion.score(properties.fusion().k(), routeWeights,
                    candidate.ranksByRoute);
        }
        ranked.sort(Comparator
                .comparingDouble((MutableCandidate candidate) -> candidate.retrievalScore)
                .reversed()
                .thenComparingInt(candidate -> candidate.rawBestRank)
                .thenComparingLong(candidate -> candidate.chunkId));
        int candidateLimit = properties.rerank().candidateLimit();
        List<MutableCandidate> limited = new ArrayList<>(ranked.subList(0,
                Math.min(candidateLimit, ranked.size())));

        List<DomainRetrievalTrace.CandidateTrace> candidateTraces = new ArrayList<>();
        for (MutableCandidate candidate : ranked) {
            candidateTraces.add(new DomainRetrievalTrace.CandidateTrace(candidate.chunkId, candidate.documentId,
                    candidate.parentId, candidate.contentHash, candidate.provenances, candidate.retrievalScore));
        }

        long rerankStarted = System.nanoTime();
        Map<Long, Double> modelScores = Map.of();
        List<DomainRerankResult.BatchTrace> batchTraces = List.of();
        boolean rerankAllFailed = false;
        boolean partialFailure = false;
        String rerankModel = properties.llm().model();
        if (!limited.isEmpty()) {
            List<DomainRerankCandidate> rerankCandidates = limited.stream()
                    .map(candidate -> new DomainRerankCandidate(candidate.chunkId, candidate.content)).toList();
            DomainRerankResult rerankResult = rerankService.score(rawQuery, hasRewrite ? rewriteQuery.strip() : null,
                    rerankCandidates, Duration.ofMillis(properties.llm().timeoutMs()));
            modelScores = rerankResult.scores();
            batchTraces = rerankResult.batches();
            rerankModel = rerankResult.model();
            rerankAllFailed = rerankResult.allFailed();
            partialFailure = rerankResult.partialFailure();
            if (rerankAllFailed) {
                warnings.add("领域知识评分暂不可用，请稍后重试");
            } else if (partialFailure) {
                warnings.add("领域知识部分候选评分失败，未将缺分候选当作可信知识：" + rerankResult.failedIds());
            }
            warnings.addAll(rerankResult.errors());
        }
        long rerankMillis = elapsed(rerankStarted);

        double retrievalWeight = properties.fusion().retrievalWeight();
        double modelWeight = 1.0 - retrievalWeight;
        double threshold = properties.fusion().threshold();
        List<DomainRetrievalTrace.ScoredTrace> scoredTraces = new ArrayList<>();
        List<DomainRetrievedCandidate> passed = new ArrayList<>();
        for (MutableCandidate candidate : limited) {
            Double modelScore = modelScores.get(candidate.chunkId);
            if (modelScore == null) {
                String reason = rerankAllFailed ? "RERANK_UNAVAILABLE" : "MISSING_SCORE";
                scoredTraces.add(new DomainRetrievalTrace.ScoredTrace(candidate.chunkId, candidate.retrievalScore,
                        null, null, false, reason));
                continue;
            }
            double finalScore = retrievalWeight * candidate.retrievalScore + modelWeight * modelScore;
            boolean passedThis = finalScore >= threshold;
            scoredTraces.add(new DomainRetrievalTrace.ScoredTrace(candidate.chunkId, candidate.retrievalScore,
                    modelScore, finalScore, passedThis, passedThis ? null : "BELOW_THRESHOLD"));
            if (passedThis) {
                passed.add(new DomainRetrievedCandidate(candidate.chunkId, candidate.documentId,
                        candidate.parentId, candidate.content, candidate.contentHash, candidate.domain,
                        candidate.embeddingModel, candidate.retrievalScore, modelScore, finalScore,
                        candidate.provenances));
            }
        }
        // 父块覆盖和同版本重命中在最终排名之后处理，不递补窗口外的子块。
        passed.sort(Comparator.comparingDouble(DomainRetrievedCandidate::finalScore).reversed());
        passed = new ArrayList<>(passed.subList(0, Math.min(passed.size(), properties.fusion().finalTopK())));
        passed.removeIf(candidate -> {
            DomainBlockReference own = known.get(candidate.id());
            boolean covered = own != null && (own.hash() == null || own.hash().equals(candidate.contentHash()))
                    || candidate.parentId() != null && known.containsKey(candidate.parentId());
            if (covered) {
                rehitIds.add(candidate.id());
            }
            return covered;
        });
        List<Long> passedIds = passed.stream().map(DomainRetrievedCandidate::id).toList();
        boolean noHits = merged.isEmpty() && routeTraces.stream().noneMatch(DomainRetrievalTrace.RouteTrace::failed);
        DomainRetrievalTrace trace = trace(trigger, rawQuery, rewriteQuery, decision, historyTurns,
                knownTopicCount, routeTraces, candidateTraces, scoredTraces, rehitIds, passedIds, batchTraces,
                rerankModel, false, rerankAllFailed, partialFailure, warnings, retrievalMillis, rerankMillis,
                elapsed(started));
        log.info("领域检索完成 trigger={} routes={} merged={} rehit={} passed={} rerankAllFailed={} elapsedMs={}",
                trigger, routeTraces.size(), merged.size(), rehitIds.size(), passedIds.size(), rerankAllFailed,
                elapsed(started));
        return new DomainRetrievalResult(passed, List.copyOf(rehitIds), passedIds, trace, false, noHits,
                rerankAllFailed, List.copyOf(warnings));
    }

    private KeywordSearchRequest keywordRequest(String query) {
        return KeywordSearchRequest.builder().index(properties.indexName()).query(query).field("content", 1f)
                .filter(SearchFilters.eq("status", 1)).topK(properties.retrieval().topKPerRoute())
                .sourceFields(SOURCE_FIELDS).timeoutMillis((long) properties.retrieval().timeoutMs()).build();
    }

    private RouteOutcome parseRoute(String source, SearchResult<Map> result, long tookMillis,
                                    List<String> warnings) {
        if (result == null) {
            return RouteOutcome.failed(source, "检索结果为空", tookMillis);
        }
        List<RouteHit> hits = new ArrayList<>();
        for (SearchHit<Map> hit : result.hits()) {
            try {
                RouteHit parsed = parseHit(hit, source);
                if (parsed != null) {
                    hits.add(parsed);
                }
            } catch (RuntimeException error) {
                warnings.add("领域检索命中字段非法，已跳过：" + source + "/" + hit.id());
            }
        }
        return new RouteOutcome(source, false, null, tookMillis, List.copyOf(hits));
    }

    private RouteHit parseHit(SearchHit<Map> hit, String routeSource) {
        if (hit == null || hit.source() == null) {
            return null;
        }
        Map<?, ?> source = hit.source();
        Long chunkId = longValue(source.get("chunkId"));
        if (chunkId == null) {
            chunkId = parseLong(hit.id());
        }
        if (chunkId == null || !String.valueOf(chunkId).equals(hit.id())) {
            return null;
        }
        Long documentId = longValue(source.get("documentId"));
        Long parentId = longValue(source.get("parentId"));
        String content = source.get("content") == null ? null : String.valueOf(source.get("content"));
        String contentHash = source.get("contentHash") == null ? null : String.valueOf(source.get("contentHash"));
        String domain = source.get("domain") == null ? null : String.valueOf(source.get("domain"));
        String embeddingModel = source.get("embeddingModel") == null ? null
                : String.valueOf(source.get("embeddingModel"));
        Integer status = intValue(source.get("status"));
        if (documentId == null || content == null || content.isBlank() || contentHash == null
                || domain == null || embeddingModel == null || status == null || status != 1) {
            return null;
        }
        return new RouteHit(routeSource, chunkId, documentId, parentId, content, contentHash, domain,
                embeddingModel, hit.rank(), hit.score());
    }

    private DomainRetrievalTrace trace(String trigger, String rawQuery, String rewriteQuery,
                                       DomainQueryDecision decision, int historyTurns, int knownTopicCount,
                                       List<DomainRetrievalTrace.RouteTrace> routes,
                                       List<DomainRetrievalTrace.CandidateTrace> candidates,
                                       List<DomainRetrievalTrace.ScoredTrace> scores, List<Long> rehitIds,
                                       List<Long> passedIds, List<DomainRerankResult.BatchTrace> batches,
                                       String rerankModel, boolean allRoutesFailed, boolean rerankAllFailed,
                                       boolean partialFailure, List<String> warnings, long retrievalMillis,
                                       long rerankMillis, long totalMillis) {
        return new DomainRetrievalTrace(trigger, rawQuery, rewriteQuery, decision.needRetrieval(),
                decision.degraded(), decision.error(), historyTurns, knownTopicCount, routes, candidates, scores,
                properties.fusion().threshold(), rehitIds, passedIds, batches, rerankModel, allRoutesFailed,
                rerankAllFailed, partialFailure, warnings, retrievalMillis, rerankMillis, totalMillis);
    }

    private double weightOf(String source) {
        return switch (source) {
            case RAW_BM25 -> properties.fusion().rawBm25();
            case RAW_VECTOR -> properties.fusion().rawVector();
            case REWRITE_BM25 -> properties.fusion().rewriteBm25();
            case REWRITE_VECTOR -> properties.fusion().rewriteVector();
            default -> 0;
        };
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

    private record RouteOutcome(String source, boolean failed, String error, long tookMillis,
                                List<RouteHit> hits) {
        private static RouteOutcome failed(String source, String error, long tookMillis) {
            return new RouteOutcome(source, true, error == null ? "unknown" : error, tookMillis, List.of());
        }
    }

    private record RouteHit(String source, long chunkId, long documentId, Long parentId, String content,
                            String contentHash, String domain, String embeddingModel, int rank, Double score) {
        private boolean sourceIsRaw() {
            return RAW_BM25.equals(source) || RAW_VECTOR.equals(source);
        }
    }

    private static final class MutableCandidate {
        private final long chunkId;
        private Long documentId;
        private Long parentId;
        private String content;
        private String contentHash;
        private String domain;
        private String embeddingModel;
        private final Map<String, Integer> ranksByRoute = new LinkedHashMap<>();
        private int rawBestRank = Integer.MAX_VALUE;
        private double retrievalScore;
        private final List<DomainRetrievalTrace.Provenance> provenances = new ArrayList<>();

        private MutableCandidate(long chunkId) {
            this.chunkId = chunkId;
        }

        private void apply(RouteHit hit) {
            if (documentId == null) {
                documentId = hit.documentId();
                parentId = hit.parentId();
                content = hit.content();
                contentHash = hit.contentHash();
                domain = hit.domain();
                embeddingModel = hit.embeddingModel();
            }
            Integer existingRank = ranksByRoute.get(hit.source());
            if (existingRank == null || hit.rank() < existingRank) {
                ranksByRoute.put(hit.source(), hit.rank());
            }
            if (hit.rank() < rawBestRank && hit.sourceIsRaw()) {
                rawBestRank = hit.rank();
            }
            provenances.add(new DomainRetrievalTrace.Provenance(hit.source(), hit.rank(), hit.score()));
        }
    }
}
