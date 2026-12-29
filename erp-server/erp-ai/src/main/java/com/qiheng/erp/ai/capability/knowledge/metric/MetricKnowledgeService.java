package com.qiheng.erp.ai.capability.knowledge.metric;


import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.common.model.ConversationTurn;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.capability.sql.DataScope;
import com.qiheng.erp.ai.capability.sql.SchemaProvider;
import com.qiheng.erp.ai.infrastructure.config.properties.AiMetricProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiMetric;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiMetricMapper;
import com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot;
import com.qiheng.erp.search.ExactSearchRequest;
import com.qiheng.erp.search.KeywordSearchRequest;
import com.qiheng.erp.search.SearchFilters;
import com.qiheng.erp.search.SearchScope;
import com.qiheng.erp.search.SearchService;
import com.qiheng.erp.search.model.MultiSearchResult;
import com.qiheng.erp.search.model.SearchRequestSpec;
import com.qiheng.erp.search.model.SearchResult;
import com.qiheng.erp.search.rerank.RerankCandidate;
import com.qiheng.erp.search.rerank.RerankException;
import com.qiheng.erp.search.rerank.RerankRequest;
import com.qiheng.erp.search.rerank.RerankResult;
import com.qiheng.erp.search.rerank.RerankService;
import com.qiheng.erp.search.fusion.RrfFusion;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Pattern;

/**
 * 指标识别、三路召回、独立评分、回表和会话知识 Map 维护。
 *
 * <p>每次新需求在统一截止时间内准备：原文 BM25 与小模型提取并行，精确/扩展一次 _msearch，
 * 仅对新候选调用独立 JSON 评分，回表 MySQL 复核状态、权限和版本后才发布；迟到或超时结果不写状态。</p>
 */
public final class MetricKnowledgeService implements AutoCloseable {

    private static final Logger log = LoggerFactory.getLogger(MetricKnowledgeService.class);
    private static final String RAW_BM25 = "RAW_BM25";
    private static final String EXACT_NAME = "EXACT_NAME";
    private static final String EXPANDED_KEYWORDS = "EXPANDED_KEYWORDS";
    private static final List<String> SOURCE_FIELDS = List.of(
            "id", "name", "aliases", "description", "keywords", "version");
    private static final int MAX_RERANK_QUERY_CHARS = 2000;
    private static final long SCORE_RESERVE_MS = 1500L;
    private static final Pattern FOLLOW_UP_CUE = Pattern.compile(
            "那|这个|那个|它|其中|上述|同样|还是|换成|改为|再看|加上|继续|同一口径|按上|这些|那些");

    private final AiMetricProperties properties;
    private final SearchService searchService;
    private final RerankService rerankService;
    private final AiMetricMapper mapper;
    private final OllamaMetricExtractor extractor;
    private final SchemaProvider schemaProvider;
    private final ObjectMapper objectMapper;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();

    public MetricKnowledgeService(AiMetricProperties properties, SearchService searchService,
                                  RerankService rerankService, AiMetricMapper mapper,
                                  OllamaMetricExtractor extractor, SchemaProvider schemaProvider,
                                  ObjectMapper objectMapper) {
        this.properties = properties;
        this.searchService = searchService;
        this.rerankService = rerankService;
        this.mapper = mapper;
        this.extractor = extractor;
        this.schemaProvider = schemaProvider;
        this.objectMapper = objectMapper;
    }

    /** MainAgentService 在开始本轮准备前创建统一预算截止点。 */
    public MetricDeadline startDeadline() {
        return MetricDeadline.start(properties.prepareTimeoutMs());
    }

    /**
     * 新需求进入 Planner 前执行一次指标知识准备。
     *
     * @param userId         可信用户 ID
     * @param conversationId 会话 ID
     * @param permissions    当前权限码
     * @param question       用户原始问题
     * @param recentTurns    已完成的最近对话轮次（不含工具消息、系统知识和摘要）
     * @param existingRaw    State 中原始 metricContext 值
     * @return 本轮准备结果（权威数据、版本信息和检索轨迹，不含智能体运行时对象）
     */
    public MetricTurnResult prepareTurn(long userId, long conversationId, List<String> permissions,
                                        String question, List<ConversationTurn> recentTurns, Object existingRaw) {
        return prepareTurn(userId, conversationId, permissions, question, recentTurns, existingRaw,
                startDeadline());
    }

    /** 使用调用方建立的统一截止点准备指标；总等待不超过剩余预算。 */
    public MetricTurnResult prepareTurn(long userId, long conversationId, List<String> permissions,
                                        String question, List<ConversationTurn> recentTurns, Object existingRaw,
                                        MetricDeadline deadline) {
        CompletableFuture<MetricTurnResult> future = CompletableFuture.supplyAsync(
                () -> prepareTurnInternal(userId, conversationId, permissions, question, recentTurns,
                        existingRaw, deadline), executor);
        try {
            long wait = deadline.remainingMillis();
            if (wait <= 0) {
                future.cancel(true);
                return timeoutTurn(question, deadline);
            }
            return future.get(wait, TimeUnit.MILLISECONDS);
        } catch (TimeoutException error) {
            future.cancel(true);
            return timeoutTurn(question, deadline);
        } catch (InterruptedException error) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return timeoutTurn(question, deadline);
        } catch (ExecutionException error) {
            log.warn("指标知识准备内部异常 conversationId={} errorType={}", conversationId,
                    error.getCause() == null ? error.getClass().getSimpleName() : error.getCause().getClass().getSimpleName());
            return unavailableTurn(question, deadline, "指标知识准备异常，本轮未使用未核验指标");
        }
    }

    private MetricTurnResult prepareTurnInternal(long userId, long conversationId, List<String> permissions,
                                                 String question, List<ConversationTurn> recentTurns, Object existingRaw,
                                                 MetricDeadline deadline) {
        List<String> warnings = new ArrayList<>();
        List<String> notices = new ArrayList<>();
        DataScope scope = DataScope.of(permissions);
        SchemaOutcome schemaOutcome = authorizedSchema(permissions, warnings, notices);
        if (schemaOutcome.failed()) {
            MetricRetrievalTrace trace = new MetricRetrievalTrace(question, MetricExtraction.EMPTY, false, 0,
                    List.of(), List.of(), List.of(), properties.rerankThreshold(), false, false, null,
                    0, 0, deadline.elapsedMillis(), List.of(), warnings);
            logSummary(userId, conversationId, 0, 0, 0, trace);
            return metricResult(Map.of(), Map.of(), Set.of(), notices, false, schemaOutcome, trace);
        }
        AuthorizedSchemaSnapshot authorizedSchema = schemaOutcome.snapshot();
        Map<Long, MetricDefinition> existing = MetricContextState.read(existingRaw, objectMapper);
        RevalidationOutcome revalidation = revalidate(existing, scope, warnings, notices);
        if (revalidation.failed()) {
            notices.add("暂时无法核实会话中的指标状态，本轮未使用历史指标。");
            MetricRetrievalTrace trace = new MetricRetrievalTrace(question, MetricExtraction.EMPTY, false, 0,
                    List.of(), List.of(), List.of(), properties.rerankThreshold(), false, false, null,
                    0, 0, deadline.elapsedMillis(), List.of(), warnings);
            logSummary(userId, conversationId, existing.size(), 0, 0, trace);
            return metricResult(Map.of(), Map.of(), Set.of(), notices, false, schemaOutcome, trace);
        }
        Map<Long, MetricDefinition> current = revalidation.current();
        Map<Long, MetricDefinition> existingContext = new LinkedHashMap<>(current);
        String history = followUpHistory(recentTurns, question);
        if (scope.isEmpty()) {
            warnings.add("当前用户无数据模块授权，跳过指标检索且不返回全量结果");
            notices.add("当前用户权限不支持完成这项查询，无法读取业务数据。");
            MetricRetrievalTrace trace = new MetricRetrievalTrace(question, MetricExtraction.EMPTY, false, 0,
                    List.of(), List.of(), List.of(), properties.rerankThreshold(), false, false, null,
                    0, 0, deadline.elapsedMillis(), List.of(), warnings);
            logSummary(userId, conversationId, existing.size(), 0, 0, trace);
            return metricResult(existingContext, current, Set.of(), notices, true, schemaOutcome, trace);
        }
        if (deadline.expired()) {
            notices.add("本轮指标知识准备超时，未核实可用指标口径；如需计算请说明限制或重试。");
            warnings.add("指标知识准备超时");
            MetricRetrievalTrace trace = new MetricRetrievalTrace(question, MetricExtraction.EMPTY, false, 0,
                    List.of(), List.of(), List.of(), properties.rerankThreshold(), false, false, null,
                    0, 0, deadline.elapsedMillis(), List.of(), warnings);
            return metricResult(Map.of(), Map.of(), Set.of(), notices, false, schemaOutcome, trace);
        }
        SearchScope searchScope = SearchScope.forModules("moduleCode", scope.modules(), scope.admin());
        RawAndExtraction retrieved = retrieveParallel(question, history, scope, searchScope, current, deadline,
                warnings);
        ExpansionOutcome expansion = expand(retrieved.extraction().extraction(), searchScope, deadline, warnings);
        List<MetricRetrievalTrace.RouteTrace> routes = new ArrayList<>();
        routes.add(rawRoute(retrieved.raw()));
        routes.addAll(expansion.routes());
        Map<Long, MutableCandidate> merged = mergeCandidates(retrieved.raw().result(), expansion.results());
        List<MutableCandidate> toScore = merged.values().stream()
                .filter(candidate -> !current.containsKey(candidate.id))
                .toList();
        InjectionOutcome injection = scoreAndInject(question, history, scope, current, toScore, routes, deadline, warnings);
        MetricExtraction extracted = retrieved.extraction().extraction();
        boolean serviceFailure = retrieved.raw().error() != null || !retrieved.extraction().succeeded()
                || injection.rerankError() != null
                || expansion.routes().stream().anyMatch(MetricRetrievalTrace.RouteTrace::failed);
        if (injection.injectedIds().isEmpty() && !serviceFailure
                && injection.scores().stream().noneMatch(MetricRetrievalTrace.ScoredTrace::passed)) {
            addNoticeIfAbsent(notices, "本轮未新增指标知识。");
        }
        if (injection.rerankError() != null || injection.incompleteLoad()) {
            addNoticeIfAbsent(notices, "本轮部分指标未能完成核实，请说明限制或稍后重试。");
        }
        if (injection.injectedIds().isEmpty() && serviceFailure) {
            addNoticeIfAbsent(notices, "本轮未能核实所需指标口径，无法可靠计算该项。");
        }
        addConflictWarnings(current, warnings);
        MetricRetrievalTrace trace = new MetricRetrievalTrace(question, extracted,
                retrieved.extraction().succeeded(), retrieved.extraction().elapsedMillis(), routes,
                candidateTraces(merged.values()), injection.scores(), properties.fusion().enabled()
                        ? properties.fusion().threshold() : properties.rerankThreshold(),
                injection.rerankCalled(), injection.rerankSucceeded(), injection.rerankError(),
                injection.rerankMillis(), retrieved.raw().elapsedMillis() + expansion.elapsedMillis(),
                deadline.elapsedMillis(), injection.injectedIds(), warnings);
        logSummary(userId, conversationId, existing.size(), merged.size(), injection.injectedIds().size(), trace);
        return metricResult(existingContext, current, Set.copyOf(injection.injectedIds()),
                Set.copyOf(injection.invalidIds()), notices, true, schemaOutcome, trace);
    }

    private MetricTurnResult metricResult(Map<Long, MetricDefinition> existingContext,
                                          Map<Long, MetricDefinition> context, Set<Long> addedIds,
                                          List<String> notices, boolean stateReplace, SchemaOutcome schemaOutcome,
                                          MetricRetrievalTrace trace) {
        return metricResult(existingContext, context, addedIds, Set.of(), notices, stateReplace, schemaOutcome,
                trace);
    }

    private MetricTurnResult metricResult(Map<Long, MetricDefinition> existingContext,
                                          Map<Long, MetricDefinition> context, Set<Long> addedIds,
                                          Set<Long> invalidIds, List<String> notices, boolean stateReplace,
                                          SchemaOutcome schemaOutcome, MetricRetrievalTrace trace) {
        boolean tableOnly = properties.tableOnlyAuthorization() && schemaOutcome != null
                && schemaOutcome.catalog() != null;
        return new MetricTurnResult(existingContext, context, addedIds, invalidIds, notices, stateReplace,
                schemaOutcome == null ? AuthorizedSchemaSnapshot.empty() : schemaOutcome.snapshot(),
                properties.contextMaxTokens(), properties.contextOverflowTokens(),
                tableOnly, schemaOutcome == null ? null : schemaOutcome.catalog(), trace);
    }

    /**
     * 只读搜索工具入口：按用户模块权限检索指标，按当前智能体实际可见 ID/版本去重，不修改共享 Map。
     *
     * @param permissions      当前用户权限码
     * @param query            自然语言、指标名称或指标 ID
     * @param visibleVersions  当前智能体 System/工具实际可见的指标 ID 与版本
     * @return 新增指标或已存在/未命中结果
     */
    public MetricToolOutcome searchForTool(List<String> permissions, String query,
                                           Map<Long, Integer> visibleVersions) {
        long started = System.nanoTime();
        String normalized = query == null ? "" : query.strip();
        if (normalized.isEmpty()) {
            return MetricToolOutcome.unavailable(null, "query 不能为空");
        }
        List<String> warnings = new ArrayList<>();
        DataScope scope = DataScope.of(permissions == null ? List.of() : permissions);
        Map<Long, Integer> visible = visibleVersions == null ? Map.of() : visibleVersions;
        if (scope.isEmpty()) {
            warnings.add("当前用户无数据模块授权，指标搜索不返回结果");
            return new MetricToolOutcome(List.of(), List.of(), List.of(), List.copyOf(warnings), null,
                    emptyTrace(normalized, warnings, deadlineElapsed(started)));
        }
        Long idQuery = parseIdQuery(normalized);
        if (idQuery != null) {
            return searchToolById(idQuery, scope, visible, normalized, warnings, started);
        }
        MetricDeadline deadline = startDeadline();
        SearchScope searchScope = SearchScope.forModules("moduleCode", scope.modules(), scope.admin());
        RawAndExtraction retrieved = retrieveParallel(normalized, "", scope, searchScope, Map.of(), deadline,
                warnings);
        ExpansionOutcome expansion = expand(retrieved.extraction().extraction(), searchScope, deadline, warnings);
        List<MetricRetrievalTrace.RouteTrace> routes = new ArrayList<>();
        routes.add(rawRoute(retrieved.raw()));
        routes.addAll(expansion.routes());
        Map<Long, MutableCandidate> merged = mergeCandidates(retrieved.raw().result(), expansion.results());
        List<MutableCandidate> toScore = new ArrayList<>();
        List<Long> rehitIds = new ArrayList<>();
        for (MutableCandidate candidate : merged.values()) {
            Integer shownVersion = visible.get(candidate.id);
            if (shownVersion != null && Objects.equals(shownVersion, candidate.version)) {
                rehitIds.add(candidate.id);
            } else {
                toScore.add(candidate);
            }
        }
        if (routeWeights(routes).values().stream().mapToDouble(Double::doubleValue).sum() <= 0) {
            warnings.add("指标检索服务暂不可用，未能搜索指标");
            return MetricToolOutcome.unavailable(trace(normalized, retrieved.extraction().extraction(), routes,
                    merged, List.of(), rehitIds, warnings, deadline, started), "指标检索服务暂不可用");
        }
        List<MetricRetrievalTrace.ScoredTrace> scored = new ArrayList<>();
        List<ScoredCandidate> passed = new ArrayList<>();
        if (!toScore.isEmpty()) {
            RerankOutcome rerank = rerankAll(normalized, "", toScore, deadline);
            if (rerank.error != null) {
                warnings.add("指标重排失败：" + rerank.error);
                return MetricToolOutcome.unavailable(trace(normalized, retrieved.extraction().extraction(), routes,
                        merged, List.of(), rehitIds, warnings, deadline, started), "指标重排服务暂不可用");
            }
            Map<String, Double> weights = routeWeights(routes);
            for (MutableCandidate candidate : toScore) {
                Double score = rerank.scores.get(candidate.id);
                Double retrievalScore = null;
                Double finalScore = score;
                if (score != null && properties.fusion().enabled()) {
                    var config = properties.fusion();
                    Map<String, Integer> ranks = new LinkedHashMap<>();
                    for (var provenance : candidate.provenances) {
                        int rank = EXACT_NAME.equals(provenance.source()) ? 1 : provenance.rank();
                        ranks.merge(provenance.source(), rank, Math::min);
                    }
                    retrievalScore = RrfFusion.score(config.k(), weights, ranks);
                    finalScore = config.retrievalWeight() * retrievalScore + (1 - config.retrievalWeight()) * score;
                }
                double threshold = properties.fusion().enabled() ? properties.fusion().threshold()
                        : properties.rerankThreshold();
                boolean pass = finalScore != null && finalScore >= threshold;
                scored.add(new MetricRetrievalTrace.ScoredTrace(candidate.id, score == null ? 0.0 : score, pass,
                        retrievalScore, finalScore));
                if (pass) {
                    passed.add(new ScoredCandidate(candidate, finalScore));
                }
            }
        }
        List<MetricDefinition> definitions = new ArrayList<>();
        List<Long> invalidIds = new ArrayList<>();
        if (!passed.isEmpty()) {
            List<Long> ids = passed.stream().map(item -> item.candidate.id).toList();
            Map<Long, AiMetric> byId = new LinkedHashMap<>();
            try {
                for (AiMetric row : mapper.selectAnyByIds(ids)) {
                    byId.put(row.getId(), row);
                }
            } catch (RuntimeException error) {
                warnings.add("指标回表读取失败");
                return MetricToolOutcome.unavailable(trace(normalized, retrieved.extraction().extraction(), routes,
                        merged, List.of(), rehitIds, warnings, deadline, started), "指标回表读取失败");
            }
            for (ScoredCandidate candidate : passed) {
                AiMetric row = byId.get(candidate.candidate.id);
                Long id = candidate.candidate.id;
                if (row == null || AiMetricConverter.isDeleted(row) || !AiMetricConverter.isEnabled(row)) {
                    warnings.add("候选指标已停用或删除：" + id);
                    invalidIds.add(id);
                    continue;
                }
                if (!allowedModule(row.getModuleCode(), scope)) {
                    warnings.add("候选指标无模块权限：" + id);
                    continue;
                }
                if (!Objects.equals(row.getVersion(), candidate.candidate.version)) {
                    warnings.add("候选指标索引版本与库版本不一致：" + id);
                    invalidIds.add(id);
                    continue;
                }
                MetricDefinition definition = AiMetricConverter.definition(row);
                Integer shown = visible.get(id);
                if (shown != null && shown == definition.version()) {
                    if (!rehitIds.contains(id)) {
                        rehitIds.add(id);
                    }
                    continue;
                }
                definitions.add(definition);
            }
        }
        MetricRetrievalTrace trace = trace(normalized, retrieved.extraction().extraction(), routes, merged, scored,
                rehitIds, warnings, deadline, started);
        return new MetricToolOutcome(definitions, rehitIds, invalidIds, warnings, null, trace);
    }

    /** 兼容旧调用：按权限与可见版本搜索指标 ID。 */
    private MetricToolOutcome searchToolById(long id, DataScope scope, Map<Long, Integer> visible, String query,
                                             List<String> warnings, long started) {
        AiMetric row;
        try {
            row = mapper.selectAnyById(id);
        } catch (RuntimeException error) {
            warnings.add("指标回表读取失败");
            return MetricToolOutcome.unavailable(null, "指标回表读取失败");
        }
        if (row == null || AiMetricConverter.isDeleted(row) || !AiMetricConverter.isEnabled(row)
                || !allowedModule(row.getModuleCode(), scope)) {
            return new MetricToolOutcome(List.of(), List.of(), List.of(id), List.copyOf(warnings), null,
                    emptyTrace(query, warnings, deadlineElapsed(started)));
        }
        MetricDefinition definition = AiMetricConverter.definition(row);
        Integer shown = visible.get(id);
        if (shown != null && shown == definition.version()) {
            return new MetricToolOutcome(List.of(), List.of(id), List.of(), List.copyOf(warnings), null,
                    emptyTrace(query, warnings, deadlineElapsed(started)));
        }
        List<Long> invalid = new ArrayList<>();
        if (shown != null && shown != definition.version()) {
            warnings.add("指标版本已更新：" + id);
        }
        MetricRetrievalTrace trace = emptyTrace(query, warnings, deadlineElapsed(started));
        return new MetricToolOutcome(List.of(definition), List.of(), invalid, List.copyOf(warnings), null, trace);
    }

    private Map<String, Double> routeWeights(List<MetricRetrievalTrace.RouteTrace> routes) {
        Map<String, Double> weights = new LinkedHashMap<>();
        for (MetricRetrievalTrace.RouteTrace route : routes) {
            if (!route.failed()) {
                double weight = switch (route.source()) {
                    case RAW_BM25 -> properties.fusion().rawWeight();
                    case EXACT_NAME -> properties.fusion().exactWeight();
                    case EXPANDED_KEYWORDS -> properties.fusion().expandedWeight();
                    default -> 0;
                };
                weights.put(route.source(), weight);
            }
        }
        return weights;
    }

    private MetricRetrievalTrace trace(String question, MetricExtraction extraction,
                                       List<MetricRetrievalTrace.RouteTrace> routes,
                                       Map<Long, MutableCandidate> merged,
                                       List<MetricRetrievalTrace.ScoredTrace> scores, List<Long> rehitIds,
                                       List<String> warnings, MetricDeadline deadline, long started) {
        List<Long> selected = new ArrayList<>();
        for (MetricRetrievalTrace.ScoredTrace score : scores) {
            if (score.passed()) {
                selected.add(score.id());
            }
        }
        if (selected.isEmpty() && !rehitIds.isEmpty()) {
            selected.addAll(rehitIds);
        }
        return new MetricRetrievalTrace(question, extraction, extraction != null, 0, routes,
                candidateTraces(merged.values()), scores, properties.fusion().enabled()
                        ? properties.fusion().threshold() : properties.rerankThreshold(),
                false, false, null, 0, 0, deadline.elapsedMillis(), selected, warnings);
    }

    private MetricRetrievalTrace emptyTrace(String question, List<String> warnings, long elapsed) {
        return new MetricRetrievalTrace(question, MetricExtraction.EMPTY, false, 0, List.of(), List.of(), List.of(),
                properties.fusion().enabled() ? properties.fusion().threshold() : properties.rerankThreshold(),
                false, false, null, 0, 0, elapsed, List.of(), warnings);
    }

    private long deadlineElapsed(long started) {
        return elapsed(started);
    }

    private Long parseIdQuery(String query) {
        if (query == null) {
            return null;
        }
        String trimmed = query.trim();
        if (trimmed.matches("\\d{1,18}")) {
            return parseLong(trimmed);
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("(?i)^(?:id|指标)\\s*[:：]?\\s*(\\d{1,18})$").matcher(trimmed);
        return matcher.matches() ? parseLong(matcher.group(1)) : null;
    }

    /**
     * 恢复已有运行（如确认恢复）时只批量复核历史指标，不重新检索。
     */
    public MetricTurnResult revalidateOnly(List<String> permissions, Object existingRaw) {
        return revalidateOnly(permissions, existingRaw, startDeadline());
    }

    /** 在统一预算内复核历史指标；超时或异常时返回不可替换 State 的降级结果。 */
    public MetricTurnResult revalidateOnly(List<String> permissions, Object existingRaw, MetricDeadline deadline) {
        CompletableFuture<MetricTurnResult> future = CompletableFuture.supplyAsync(
                () -> revalidateOnlyInternal(permissions, existingRaw, deadline), executor);
        try {
            long wait = deadline.remainingMillis();
            if (wait <= 0) {
                future.cancel(true);
                return revalidateTimeoutTurn(deadline);
            }
            return future.get(wait, TimeUnit.MILLISECONDS);
        } catch (TimeoutException error) {
            future.cancel(true);
            return revalidateTimeoutTurn(deadline);
        } catch (InterruptedException error) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return revalidateTimeoutTurn(deadline);
        } catch (ExecutionException error) {
            log.warn("指标知识恢复复核内部异常 errorType={}",
                    error.getCause() == null ? error.getClass().getSimpleName()
                            : error.getCause().getClass().getSimpleName());
            return unavailableTurn(null, deadline, "指标知识复核异常，本轮未使用历史指标");
        }
    }

    private MetricTurnResult revalidateOnlyInternal(List<String> permissions, Object existingRaw,
                                                    MetricDeadline deadline) {
        List<String> warnings = new ArrayList<>();
        List<String> notices = new ArrayList<>();
        DataScope scope = DataScope.of(permissions);
        SchemaOutcome schemaOutcome = authorizedSchema(permissions, warnings, notices);
        if (schemaOutcome.failed()) {
            MetricRetrievalTrace trace = new MetricRetrievalTrace(null, MetricExtraction.EMPTY, false, 0,
                    List.of(), List.of(), List.of(), properties.rerankThreshold(), false, false, null,
                    0, 0, deadline.elapsedMillis(), List.of(), warnings);
            return metricResult(Map.of(), Map.of(), Set.of(), notices, false, null, trace);
        }
        Map<Long, MetricDefinition> existing = MetricContextState.read(existingRaw, objectMapper);
        RevalidationOutcome revalidation = revalidate(existing, scope, warnings, notices);
        Map<Long, MetricDefinition> current = revalidation.current();
        if (revalidation.failed()) {
            notices.add("暂时无法核实会话中的指标状态，本轮未使用历史指标。");
            current = Map.of();
        }
        if (scope.isEmpty() && !revalidation.failed()) {
            addNoticeIfAbsent(notices, "当前用户权限不支持完成这项查询，无法读取业务数据。");
        }
        addConflictWarnings(current, warnings);
        MetricRetrievalTrace trace = new MetricRetrievalTrace(null, MetricExtraction.EMPTY, false, 0,
                List.of(), List.of(), List.of(), properties.rerankThreshold(), false, false, null,
                0, 0, deadline.elapsedMillis(), List.of(), warnings);
        return metricResult(revalidation.failed() ? Map.of() : current, revalidation.failed() ? Map.of() : current,
                Set.of(), notices, !revalidation.failed(), schemaOutcome, trace);
    }

    private MetricTurnResult revalidateTimeoutTurn(MetricDeadline deadline) {
        String warning = "指标会话状态复核超过 " + properties.prepareTimeoutMs() + "ms 预算，本轮未使用历史指标";
        List<String> warnings = List.of(warning);
        List<String> notices = List.of("暂时无法核实会话中的指标状态，本轮未使用历史指标。");
        MetricRetrievalTrace trace = new MetricRetrievalTrace(null, MetricExtraction.EMPTY, false, 0,
                List.of(), List.of(), List.of(), properties.rerankThreshold(), false, false, null,
                0, 0, deadline.elapsedMillis(), List.of(), warnings);
        log.warn("指标会话状态复核超时 timeoutMs={} elapsedMs={}", properties.prepareTimeoutMs(),
                deadline.elapsedMillis());
        return metricResult(Map.of(), Map.of(), Set.of(), notices, false, null, trace);
    }

    private MetricTurnResult timeoutTurn(String question, MetricDeadline deadline) {
        String warning = "指标知识准备超过 " + properties.prepareTimeoutMs() + "ms 预算，本轮未使用未核验指标";
        List<String> warnings = List.of(warning);
        List<String> notices = List.of("本轮指标知识准备超时，未核实可用指标口径；如需计算请说明限制或重试。");
        MetricRetrievalTrace trace = new MetricRetrievalTrace(question, MetricExtraction.EMPTY, false, 0,
                List.of(), List.of(), List.of(), properties.rerankThreshold(), false, false, null,
                0, 0, deadline.elapsedMillis(), List.of(), warnings);
        log.warn("指标知识准备超时 timeoutMs={} elapsedMs={}", properties.prepareTimeoutMs(),
                deadline.elapsedMillis());
        return metricResult(Map.of(), Map.of(), Set.of(), notices, false, null, trace);
    }

    private MetricTurnResult unavailableTurn(String question, MetricDeadline deadline, String warning) {
        List<String> warnings = List.of(warning);
        List<String> notices = List.of("本轮指标知识准备异常，未使用未核验指标；如需计算请说明限制或重试。");
        MetricRetrievalTrace trace = new MetricRetrievalTrace(question, MetricExtraction.EMPTY, false, 0,
                List.of(), List.of(), List.of(), properties.rerankThreshold(), false, false, null,
                0, 0, deadline.elapsedMillis(), List.of(), warnings);
        return metricResult(Map.of(), Map.of(), Set.of(), notices, false, null, trace);
    }

    private RawAndExtraction retrieveParallel(String question, String history, DataScope scope,
                                              SearchScope searchScope, Map<Long, MetricDefinition> current,
                                              MetricDeadline deadline, List<String> warnings) {
        long retrievalWait = Math.max(1L, deadline.remainingMillisAfterReserve(SCORE_RESERVE_MS));
        long waitUntil = System.nanoTime() + retrievalWait * 1_000_000L;
        KeywordSearchRequest rawRequest = rawRequest(question, retrievalWait);
        // 原文检索无需等待名称查询，先启动；提取分支在自身线程内查询授权名称后调用模型。
        CompletableFuture<RawOutcome> rawFuture = CompletableFuture.supplyAsync(
                () -> runRaw(rawRequest, searchScope), executor);
        CompletableFuture<ExtractionOutcome> extractionFuture = CompletableFuture.supplyAsync(() -> {
            List<String> nameHints = availableNames(scope, question, history, current, warnings);
            long extractionTimeout = Math.max(1L, deadline.remainingMillisAfterReserve(SCORE_RESERVE_MS));
            return runExtraction(question, history, nameHints, Duration.ofMillis(extractionTimeout));
        }, executor);
        RawOutcome raw = awaitRaw(rawFuture, waitUntil);
        ExtractionOutcome extraction = awaitExtraction(extractionFuture, waitUntil);
        if (raw.error != null) {
            warnings.add("原文 BM25 查询失败：" + raw.error);
        }
        if (!extraction.succeeded) {
            warnings.add("指标提取失败，仅使用原文召回：" + extraction.error);
        }
        return new RawAndExtraction(raw, extraction);
    }

    private RawOutcome awaitRaw(CompletableFuture<RawOutcome> future, long waitUntilNanos) {
        if (future.isDone()) {
            return future.join();
        }
        long remaining = waitUntilNanos - System.nanoTime();
        if (remaining <= 0) {
            future.cancel(true);
            return new RawOutcome(null, "TIMEOUT: 原文检索超过检索阶段预算", 0);
        }
        try {
            return future.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            future.cancel(true);
            return new RawOutcome(null, "TIMEOUT: 原文检索超过检索阶段预算", 0);
        } catch (InterruptedException error) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return new RawOutcome(null, "INTERRUPTED", 0);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause() == null ? error : error.getCause();
            return new RawOutcome(null, cause.getClass().getSimpleName() + ": " + safeMessage(cause), 0);
        }
    }

    private ExtractionOutcome awaitExtraction(CompletableFuture<ExtractionOutcome> future, long waitUntilNanos) {
        if (future.isDone()) {
            return future.join();
        }
        long remaining = waitUntilNanos - System.nanoTime();
        if (remaining <= 0) {
            future.cancel(true);
            return new ExtractionOutcome(MetricExtraction.EMPTY, false, "TIMEOUT: 指标提取超过检索阶段预算", 0);
        }
        try {
            return future.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            future.cancel(true);
            return new ExtractionOutcome(MetricExtraction.EMPTY, false, "TIMEOUT: 指标提取超过检索阶段预算", 0);
        } catch (InterruptedException error) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            return new ExtractionOutcome(MetricExtraction.EMPTY, false, "INTERRUPTED", 0);
        } catch (ExecutionException error) {
            Throwable cause = error.getCause() == null ? error : error.getCause();
            return new ExtractionOutcome(MetricExtraction.EMPTY, false,
                    cause.getClass().getSimpleName() + ": " + safeMessage(cause), 0);
        }
    }

    private MetricRetrievalTrace.RouteTrace rawRoute(RawOutcome raw) {
        return new MetricRetrievalTrace.RouteTrace(RAW_BM25, raw.error != null, raw.error, raw.elapsedMillis,
                hitTraces(raw.result));
    }

    private ExpansionOutcome expand(MetricExtraction extracted, SearchScope searchScope, MetricDeadline deadline,
                                    List<String> warnings) {
        long started = System.nanoTime();
        List<MetricRetrievalTrace.RouteTrace> routes = new ArrayList<>();
        Map<String, SearchResult<MetricCandidate>> results = new LinkedHashMap<>();
        if (extracted.metrics().isEmpty() && extracted.keywords().isEmpty()) {
            return new ExpansionOutcome(routes, results, elapsed(started));
        }
        long wait = Math.max(1L, deadline.remainingMillisAfterReserve(SCORE_RESERVE_MS));
        List<SearchRequestSpec> requests = new ArrayList<>();
        List<String> sources = new ArrayList<>();
        if (!extracted.metrics().isEmpty()) {
            requests.add(ExactSearchRequest.builder()
                    .index(properties.indexName()).fields("name.keyword", "aliases.keyword")
                    .values(extracted.metrics()).filter(SearchFilters.eq("status", 1))
                    .sourceFields(SOURCE_FIELDS).topK(properties.retrievalTopK()).timeoutMillis(wait).build());
            sources.add(EXACT_NAME);
        }
        if (!extracted.keywords().isEmpty()) {
            requests.add(expandedRequest(String.join(" ", extracted.keywords()), wait));
            sources.add(EXPANDED_KEYWORDS);
        }
        CompletableFuture<MultiSearchResult<MetricCandidate>> future = CompletableFuture.supplyAsync(
                () -> searchService.multiSearch(requests, searchScope, MetricCandidate.class), executor);
        MultiSearchResult<MetricCandidate> batch;
        try {
            batch = awaitExpansion(future, wait);
        } catch (RuntimeException error) {
            long failedElapsed = elapsed(started);
            String reason = error.getClass().getSimpleName() + ": " + safeMessage(error);
            for (String source : sources) {
                routes.add(new MetricRetrievalTrace.RouteTrace(source, true, reason, failedElapsed, List.of()));
            }
            warnings.add("扩展检索失败：" + reason);
            return new ExpansionOutcome(routes, results, failedElapsed);
        }
        for (int routeIndex = 0; routeIndex < sources.size(); routeIndex++) {
            String source = sources.get(routeIndex);
            if (routeIndex >= batch.routes().size()) {
                String error = "批量检索缺少该路响应";
                routes.add(new MetricRetrievalTrace.RouteTrace(source, true, error, batch.tookMillis(), List.of()));
                warnings.add(source + " 查询缺少响应");
                continue;
            }
            MultiSearchResult.Route<MetricCandidate> route = batch.routes().get(routeIndex);
            if (route.failed()) {
                routes.add(new MetricRetrievalTrace.RouteTrace(source, true, route.error(), batch.tookMillis(),
                        List.of()));
                warnings.add(source + " 查询失败：" + route.error());
            } else {
                SearchResult<MetricCandidate> result = route.resultOrEmpty();
                results.put(source, result);
                routes.add(new MetricRetrievalTrace.RouteTrace(source, false, null, batch.tookMillis(),
                        hitTraces(result)));
            }
        }
        return new ExpansionOutcome(routes, results, elapsed(started));
    }

    private MultiSearchResult<MetricCandidate> awaitExpansion(
            CompletableFuture<MultiSearchResult<MetricCandidate>> future, long timeoutMillis) {
        long waitUntil = System.nanoTime() + timeoutMillis * 1_000_000L;
        long remaining = waitUntil - System.nanoTime();
        try {
            if (future.isDone()) {
                return future.join();
            }
            if (remaining <= 0) {
                future.cancel(true);
                throw new RuntimeException("扩展检索超时");
            }
            return future.get(remaining, TimeUnit.NANOSECONDS);
        } catch (TimeoutException error) {
            future.cancel(true);
            throw new RuntimeException("扩展检索超时");
        } catch (InterruptedException error) {
            future.cancel(true);
            Thread.currentThread().interrupt();
            throw new RuntimeException("扩展检索被中断");
        } catch (ExecutionException error) {
            Throwable cause = error.getCause() == null ? error : error.getCause();
            if (cause instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new RuntimeException(cause.getClass().getSimpleName() + ": " + safeMessage(cause), cause);
        }
    }

    private Map<Long, MutableCandidate> mergeCandidates(SearchResult<MetricCandidate> raw,
                                                        Map<String, SearchResult<MetricCandidate>> expanded) {
        Map<Long, MutableCandidate> merged = new LinkedHashMap<>();
        addHits(merged, RAW_BM25, raw);
        addHits(merged, EXACT_NAME, expanded.get(EXACT_NAME));
        addHits(merged, EXPANDED_KEYWORDS, expanded.get(EXPANDED_KEYWORDS));
        return merged;
    }

    private InjectionOutcome scoreAndInject(String question, String history, DataScope scope,
                                            Map<Long, MetricDefinition> current,
                                            List<MutableCandidate> toScore, List<MetricRetrievalTrace.RouteTrace> routes,
                                            MetricDeadline deadline,
                                            List<String> warnings) {
        if (toScore.isEmpty()) {
            return new InjectionOutcome(List.of(), false, false, null, 0, List.of());
        }
        if (properties.fusion().enabled() && routes.stream()
                .mapToDouble(route -> fusionWeight(route.source(), properties.fusion())).sum() <= 0) {
            String reason = "当前参与检索路径的融合权重总和为零";
            warnings.add(reason);
            return new InjectionOutcome(List.of(), false, false, reason, 0, List.of());
        }
        if (deadline.expired()) {
            String reason = "TIMEOUT: 指标准备超时，未评分新候选";
            warnings.add("指标重排失败，未注入新候选：" + reason);
            return new InjectionOutcome(List.of(), false, false, reason, 0, List.of());
        }
        long started = System.nanoTime();
        RerankOutcome rerank = rerankAll(question, history, toScore, deadline);
        long rerankMillis = elapsed(started);
        if (rerank.error != null) {
            warnings.add("指标重排失败，未注入新候选：" + rerank.error);
            return new InjectionOutcome(List.of(), rerank.called, false, rerank.error, rerankMillis, List.of());
        }
        List<MetricRetrievalTrace.ScoredTrace> scored = new ArrayList<>();
        List<ScoredCandidate> passed = new ArrayList<>();
        for (MutableCandidate candidate : toScore) {
            Double score = rerank.scores.get(candidate.id);
            Double retrievalScore = null;
            Double finalScore = score;
            if (score != null && properties.fusion().enabled()) {
                var config = properties.fusion();
                Map<String, Double> weights = new LinkedHashMap<>();
                for (var route : routes) {
                    weights.put(route.source(), fusionWeight(route.source(), config));
                }
                Map<String, Integer> ranks = new LinkedHashMap<>();
                for (var provenance : candidate.provenances) {
                    int rank = EXACT_NAME.equals(provenance.source()) ? 1 : provenance.rank();
                    ranks.merge(provenance.source(), rank, Math::min);
                }
                retrievalScore = RrfFusion.score(config.k(), weights, ranks);
                finalScore = config.retrievalWeight() * retrievalScore + (1 - config.retrievalWeight()) * score;
            }
            double threshold = properties.fusion().enabled() ? properties.fusion().threshold()
                    : properties.rerankThreshold();
            boolean pass = finalScore != null && finalScore >= threshold;
            scored.add(new MetricRetrievalTrace.ScoredTrace(candidate.id, score == null ? 0.0 : score,
                    pass, retrievalScore, finalScore));
            if (pass) {
                passed.add(new ScoredCandidate(candidate, finalScore));
            }
        }
        LoadOutcome load = loadAndMerge(passed, current, scope, deadline, warnings);
        List<Long> injected = load.injectedIds();
        if (!passed.isEmpty() && injected.isEmpty()) {
            warnings.add("通过阈值的候选均未通过回表复核，未注入新指标");
        }
        return new InjectionOutcome(scored, true, true, null, rerankMillis, injected, load.incomplete(),
                load.invalidIds());
    }

    private double fusionWeight(String source, AiMetricProperties.Fusion config) {
        return switch (source) {
            case RAW_BM25 -> config.rawWeight();
            case EXACT_NAME -> config.exactWeight();
            case EXPANDED_KEYWORDS -> config.expandedWeight();
            default -> throw new IllegalStateException("未知指标检索路径");
        };
    }

    private RevalidationOutcome revalidate(Map<Long, MetricDefinition> existing, DataScope scope,
                                           List<String> warnings, List<String> notices) {
        if (existing == null || existing.isEmpty()) {
            return new RevalidationOutcome(new LinkedHashMap<>(), false);
        }
        if (scope.isEmpty()) {
            warnings.add("当前用户无数据模块授权，已移除会话中已有指标");
            return new RevalidationOutcome(new LinkedHashMap<>(), false);
        }
        List<AiMetric> rows;
        try {
            rows = mapper.selectAnyByIds(existing.keySet());
        } catch (RuntimeException error) {
            warnings.add("指标权限与版本复核失败，暂停使用会话中已有指标");
            log.warn("指标会话状态复核失败 errorType={}", error.getClass().getSimpleName());
            return new RevalidationOutcome(Map.of(), true);
        }
        Map<Long, AiMetric> byId = new LinkedHashMap<>();
        for (AiMetric row : rows) {
            byId.put(row.getId(), row);
        }
        Map<Long, MetricDefinition> current = new TreeMap<>();
        for (Long id : existing.keySet()) {
            AiMetric row = byId.get(id);
            if (row == null || AiMetricConverter.isDeleted(row) || !AiMetricConverter.isEnabled(row)) {
                warnings.add("已有指标因停用或删除移出会话：" + id);
                continue;
            }
            if (!allowedModule(row.getModuleCode(), scope)) {
                warnings.add("已有指标因权限变化移出会话：" + id);
                continue;
            }
            // 以 MySQL 权威记录刷新；版本变化时更新定义并明确提示口径变化，禁止静默复算历史。
            MetricDefinition previous = existing.get(id);
            MetricDefinition refreshed = AiMetricConverter.definition(row);
            if (previous.version() != refreshed.version()) {
                warnings.add("已有指标已按库中最新版本刷新：" + id);
                if (notices != null) {
                    notices.add("指标「" + refreshed.name() + "」（ID " + id + "）已从 v" + previous.version()
                            + " 更新为 v" + refreshed.version()
                            + "；涉及历史结果复算时必须明确说明口径变化，不得静默更换口径");
                }
            }
            current.put(id, refreshed);
        }
        return new RevalidationOutcome(new LinkedHashMap<>(current), false);
    }

    private RawOutcome runRaw(KeywordSearchRequest request, SearchScope scope) {
        long started = System.nanoTime();
        try {
            SearchResult<MetricCandidate> result = searchService.keywordSearch(request, scope, MetricCandidate.class);
            return new RawOutcome(result, null, elapsed(started));
        } catch (RuntimeException error) {
            return new RawOutcome(null, error.getClass().getSimpleName() + ": " + safeMessage(error),
                    elapsed(started));
        }
    }

    private ExtractionOutcome runExtraction(String question, String history, List<String> names,
                                            Duration timeout) {
        long started = System.nanoTime();
        try {
            MetricExtraction extraction = extractor.extract(question, history, names, timeout);
            return new ExtractionOutcome(extraction, true, null, elapsed(started));
        } catch (RuntimeException error) {
            return new ExtractionOutcome(MetricExtraction.EMPTY, false,
                    error.getClass().getSimpleName() + ": " + safeMessage(error), elapsed(started));
        }
    }

    private KeywordSearchRequest rawRequest(String question, long timeoutMillis) {
        KeywordSearchRequest.KeywordSearchRequestBuilder builder = KeywordSearchRequest.builder()
                .index(properties.indexName()).query(question == null ? "" : question.trim())
                .filter(SearchFilters.eq("status", 1))
                .sourceFields(SOURCE_FIELDS).topK(properties.retrievalTopK())
                .timeoutMillis(Math.max(1L, Math.min(600_000L, timeoutMillis)));
        addWeightedFields(builder);
        return builder.build();
    }

    private KeywordSearchRequest expandedRequest(String query, long timeoutMillis) {
        KeywordSearchRequest.KeywordSearchRequestBuilder builder = KeywordSearchRequest.builder()
                .index(properties.indexName()).query(query)
                .filter(SearchFilters.eq("status", 1))
                .sourceFields(SOURCE_FIELDS).topK(properties.retrievalTopK())
                .timeoutMillis(Math.max(1L, Math.min(600_000L, timeoutMillis)));
        addWeightedFields(builder);
        return builder.build();
    }

    private void addWeightedFields(KeywordSearchRequest.KeywordSearchRequestBuilder builder) {
        if (properties.nameWeight() > 0) {
            builder.field("name", properties.nameWeight());
        }
        if (properties.aliasWeight() > 0) {
            builder.field("aliases", properties.aliasWeight());
        }
        if (properties.keywordWeight() > 0) {
            builder.field("keywords", properties.keywordWeight());
        }
        if (properties.descriptionWeight() > 0) {
            builder.field("description", properties.descriptionWeight());
        }
    }

    /**
     * 读取授权范围内的启用名称并按本轮相关性排序：原问明确出现的名称、已复核历史名称优先，再用剩余名称补足。
     */
    private List<String> availableNames(DataScope scope, String question, String history,
                                        Map<Long, MetricDefinition> current, List<String> warnings) {
        try {
            List<AiMetric> rows = scope.admin()
                    ? mapper.selectEnabledNameHintsAll()
                    : mapper.selectEnabledNameHintsByModules(scope.modules());
            if (rows == null) {
                return List.of();
            }
            String normalizedQuestion = question == null ? "" : question.trim();
            String normalizedHistory = history == null ? "" : history;
            Set<String> currentNames = new LinkedHashSet<>();
            for (MetricDefinition definition : current.values()) {
                if (definition.name() != null && !definition.name().isBlank()) {
                    currentNames.add(definition.name().trim());
                }
            }
            List<String> mentioned = new ArrayList<>();
            List<String> historical = new ArrayList<>();
            List<String> others = new ArrayList<>();
            Set<String> seen = new LinkedHashSet<>();
            for (AiMetric row : rows) {
                if (row == null || row.getName() == null || row.getName().isBlank()) {
                    continue;
                }
                String name = row.getName().trim();
                if (!seen.add(name)) {
                    continue;
                }
                if (normalizedQuestion.contains(name)) {
                    mentioned.add(name);
                } else if (currentNames.contains(name)
                        || (!normalizedHistory.isBlank() && normalizedHistory.contains(name))) {
                    historical.add(name);
                } else {
                    others.add(name);
                }
            }
            List<String> ordered = new ArrayList<>();
            ordered.addAll(mentioned);
            ordered.addAll(historical);
            ordered.addAll(others);
            int limit = Math.max(1, properties.nameHintLimit());
            return List.copyOf(ordered.size() <= limit ? ordered : ordered.subList(0, limit));
        } catch (RuntimeException error) {
            warnings.add("读取授权指标名称提示失败：" + error.getClass().getSimpleName());
            return List.of();
        }
    }

    private RerankOutcome rerankAll(String question, String history, List<MutableCandidate> candidates,
                                    MetricDeadline deadline) {
        String query = question == null ? "" : question.trim();
        if (history != null && !history.isBlank()) {
            query = query + "\n追问上下文：" + history.strip();
        }
        if (query.length() > MAX_RERANK_QUERY_CHARS) {
            query = query.substring(0, MAX_RERANK_QUERY_CHARS);
        }
        int batchSize = Math.max(1, properties.rerankBatchSize());
        int attempts = Math.max(1, properties.rerankAttempts());
        Map<Long, Double> scores = new LinkedHashMap<>();
        boolean called = false;
        for (int offset = 0; offset < candidates.size(); offset += batchSize) {
            if (deadline.expired()) {
                return new RerankOutcome(Map.of(), "TIMEOUT: 指标准备超时", called);
            }
            List<MutableCandidate> batch = candidates.subList(offset, Math.min(candidates.size(), offset + batchSize));
            List<RerankCandidate> docs = batch.stream()
                    .map(candidate -> new RerankCandidate(String.valueOf(candidate.id), rerankContent(candidate)))
                    .toList();
            RerankResult result = null;
            String lastError = null;
            for (int attempt = 1; attempt <= attempts; attempt++) {
                if (deadline.expired()) {
                    lastError = "TIMEOUT: 指标准备超时";
                    break;
                }
                Duration remaining = deadline.remainingDuration();
                if (remaining.isZero() || remaining.isNegative()) {
                    lastError = "TIMEOUT: 指标准备超时";
                    break;
                }
                try {
                    RerankRequest request = new RerankRequest(query, docs, null);
                    called = true;
                    RerankResult attemptResult = rerankService.supportsDeadline()
                            ? rerankService.rerank(request, remaining)
                            : rerankService.rerank(request);
                    validateRerank(attemptResult, batch);
                    result = attemptResult;
                    break;
                } catch (RuntimeException error) {
                    lastError = error.getClass().getSimpleName() + ": " + safeMessage(error);
                }
            }
            if (result == null) {
                return new RerankOutcome(Map.of(), lastError == null ? "重排重试耗尽" : lastError, called);
            }
            for (RerankResult.RerankScore score : result.scores()) {
                scores.put(Long.parseLong(score.id()), score.score());
            }
        }
        return new RerankOutcome(scores, null, called);
    }

    private void validateRerank(RerankResult result, List<MutableCandidate> batch) {
        if (result == null || result.scores().size() != batch.size()) {
            throw new RerankException("重排结果数量与候选不一致");
        }
        Set<Long> expected = new LinkedHashSet<>();
        for (MutableCandidate candidate : batch) {
            expected.add(candidate.id);
        }
        Set<Long> seen = new LinkedHashSet<>();
        for (RerankResult.RerankScore score : result.scores()) {
            long id;
            try {
                id = Long.parseLong(score.id());
            } catch (NumberFormatException error) {
                throw new RerankException("重排结果包含非法指标 ID");
            }
            if (!expected.contains(id) || !seen.add(id)) {
                throw new RerankException("重排结果指标 ID 不属于候选或重复");
            }
            if (!Double.isFinite(score.score()) || score.score() < 0.0 || score.score() > 1.0) {
                throw new RerankException("重排结果分数无效");
            }
        }
        if (seen.size() != expected.size()) {
            throw new RerankException("重排结果遗漏候选");
        }
    }

    /** 独立评分仅使用名称和业务定义两行，不额外提供关键词、别名、表名、公式或取数说明。 */
    private String rerankContent(MutableCandidate candidate) {
        String name = candidate.name == null ? "" : candidate.name.trim();
        String description = candidate.description == null ? "" : candidate.description.trim();
        return "名称：" + name + "\n定义：" + description;
    }

    private LoadOutcome loadAndMerge(List<ScoredCandidate> passed, Map<Long, MetricDefinition> current,
                                    DataScope scope, MetricDeadline deadline, List<String> warnings) {
        if (passed.isEmpty()) {
            return new LoadOutcome(List.of(), false);
        }
        if (deadline.expired()) {
            warnings.add("指标回表前已超时，未注入新候选");
            return new LoadOutcome(List.of(), true);
        }
        List<Long> ids = passed.stream().map(item -> item.candidate.id).toList();
        List<AiMetric> rows;
        try {
            rows = mapper.selectAnyByIds(ids);
        } catch (RuntimeException error) {
            warnings.add("指标回表读取失败，未注入新候选");
            log.warn("指标回表失败 ids={} errorType={}", ids.size(), error.getClass().getSimpleName());
            return new LoadOutcome(List.of(), true);
        }
        if (deadline.expired()) {
            warnings.add("指标回表已超时，未注入新候选");
            return new LoadOutcome(List.of(), true);
        }
        Map<Long, AiMetric> byId = new LinkedHashMap<>();
        for (AiMetric row : rows) {
            byId.put(row.getId(), row);
        }
        List<Long> injected = new ArrayList<>();
        List<Long> invalid = new ArrayList<>();
        for (ScoredCandidate scored : passed) {
            Long id = scored.candidate.id;
            AiMetric row = byId.get(id);
            if (row == null || AiMetricConverter.isDeleted(row) || !AiMetricConverter.isEnabled(row)) {
                warnings.add("候选指标回表后已停用或删除，跳过：" + id);
                invalid.add(id);
                continue;
            }
            if (!allowedModule(row.getModuleCode(), scope)) {
                warnings.add("候选指标回表后无模块权限，跳过：" + id);
                continue;
            }
            if (!Objects.equals(row.getVersion(), scored.candidate.version)) {
                warnings.add("候选指标索引版本与库版本不一致，未沿用旧评分：" + id);
                invalid.add(id);
                continue;
            }
            current.put(id, AiMetricConverter.definition(row));
            injected.add(id);
        }
        return new LoadOutcome(List.copyOf(injected), injected.size() != passed.size(), List.copyOf(invalid));
    }

    private void addNoticeIfAbsent(List<String> notices, String notice) {
        if (notice != null && !notice.isBlank() && !notices.contains(notice)) {
            notices.add(notice);
        }
    }

    private void addHits(Map<Long, MutableCandidate> merged, String source,
                         SearchResult<MetricCandidate> result) {
        if (result == null || result.hits().isEmpty()) {
            return;
        }
        int rank = 1;
        for (var hit : result.hits()) {
            MetricCandidate doc = hit.source();
            Long id = doc == null ? null : doc.id();
            Long documentId = parseLong(hit.id());
            if (documentId == null || (id != null && !id.equals(documentId))) {
                log.warn("指标索引文档 ID 无效或与内容 ID 不一致，跳过异常命中");
                rank++;
                continue;
            }
            id = documentId;
            if (id == null) {
                rank++;
                continue;
            }
            int effectiveRank = hit.rank() > 0 ? hit.rank() : rank;
            Long candidateId = id;
            MutableCandidate candidate = merged.computeIfAbsent(candidateId, key -> new MutableCandidate(candidateId));
            if (candidate.name == null && doc != null) {
                candidate.name = doc.name();
                candidate.aliases = doc.aliases() == null ? List.of() : doc.aliases();
                candidate.description = doc.description();
                candidate.keywords = doc.keywords() == null ? List.of() : doc.keywords();
                candidate.version = doc.version();
            }
            candidate.provenances.add(new MetricRetrievalTrace.Provenance(source, effectiveRank, hit.score()));
            rank++;
        }
    }

    private List<MetricRetrievalTrace.HitTrace> hitTraces(SearchResult<MetricCandidate> result) {
        if (result == null) {
            return List.of();
        }
        List<MetricRetrievalTrace.HitTrace> traces = new ArrayList<>();
        int rank = 1;
        for (var hit : result.hits()) {
            MetricCandidate doc = hit.source();
            Long id = doc != null && doc.id() != null ? doc.id() : parseLong(hit.id());
            traces.add(new MetricRetrievalTrace.HitTrace(id, hit.rank() > 0 ? hit.rank() : rank,
                    hit.score(), doc == null ? null : doc.version()));
            rank++;
        }
        return traces;
    }

    private List<MetricRetrievalTrace.CandidateTrace> candidateTraces(Collection<MutableCandidate> candidates) {
        List<MetricRetrievalTrace.CandidateTrace> traces = new ArrayList<>();
        for (MutableCandidate candidate : candidates) {
            traces.add(new MetricRetrievalTrace.CandidateTrace(candidate.id, candidate.name, candidate.version,
                    candidate.provenances));
        }
        return traces;
    }

    private SchemaOutcome authorizedSchema(List<String> permissions, List<String> warnings, List<String> notices) {
        if (schemaProvider == null) {
            warnings.add("未装配授权 Schema，指标依赖按受限处理");
            addNoticeIfAbsent(notices, "暂时无法核实本次查询可用的数据范围，请稍后重试。");
            return new SchemaOutcome(AuthorizedSchemaSnapshot.empty(), null, true);
        }
        try {
            // 每轮新需求重新读取当前授权表和列，避免沿用缓存中的旧字段权限。
            AuthorizedSchemaSnapshot snapshot = schemaProvider.provideFreshSnapshot(permissions);
            if (snapshot == null) {
                warnings.add("读取授权表清单为空，指标依赖按受限处理");
                addNoticeIfAbsent(notices, "暂时无法核实本次查询可用的数据范围，请稍后重试。");
                return new SchemaOutcome(AuthorizedSchemaSnapshot.empty(), null, true);
            }
            AuthorizedSchemaSnapshot catalog = null;
            DataScope scope = DataScope.of(permissions);
            if (properties.tableOnlyAuthorization() && !scope.isEmpty()) {
                // 全表目录只用于验证数据声明，绝不替代用户的授权快照。
                catalog = scope.admin() ? snapshot : schemaProvider.provideFreshSnapshot(List.of("*"));
                if (catalog == null || catalog.tableNames().isEmpty()) {
                    warnings.add("读取指标全表目录失败，暂停指标知识注入");
                    addNoticeIfAbsent(notices, "暂时无法核实本次查询可用的数据范围，请稍后重试。");
                    return new SchemaOutcome(AuthorizedSchemaSnapshot.empty(), null, true);
                }
            }
            return new SchemaOutcome(snapshot, catalog, false);
        } catch (RuntimeException error) {
            warnings.add("读取授权表清单失败，指标依赖按受限处理");
            addNoticeIfAbsent(notices, "暂时无法核实本次查询可用的数据范围，请稍后重试。");
            return new SchemaOutcome(AuthorizedSchemaSnapshot.empty(), null, true);
        }
    }

    /** 同一名称存在不同公式/单位时在轨迹中提示口径冲突，渲染区还会要求模型向用户澄清。 */
    private void addConflictWarnings(Map<Long, MetricDefinition> definitions, List<String> warnings) {
        Map<String, List<MetricDefinition>> byName = new LinkedHashMap<>();
        for (MetricDefinition definition : definitions.values()) {
            String name = definition.name() == null ? "" : definition.name().trim();
            if (!name.isEmpty()) {
                byName.computeIfAbsent(name, ignored -> new ArrayList<>()).add(definition);
            }
        }
        for (Map.Entry<String, List<MetricDefinition>> entry : byName.entrySet()) {
            if (entry.getValue().size() < 2) {
                continue;
            }
            Set<String> formulas = new LinkedHashSet<>();
            for (MetricDefinition definition : entry.getValue()) {
                formulas.add(definition.formula().trim() + "|" + definition.unit().trim());
            }
            if (formulas.size() > 1) {
                warnings.add("指标名称存在多个不同口径定义，需要向用户澄清：" + entry.getKey());
            }
        }
    }

    /**
     * 仅追问、代词指代或省略对象时带最近用户消息，不把旧助手公式/工具输出送给提取或评分模型。
     */
    private String followUpHistory(List<ConversationTurn> turns, String question) {
        if (turns == null || turns.isEmpty() || question == null
                || !FOLLOW_UP_CUE.matcher(question).find()) {
            return "";
        }
        int maxTurns = Math.max(1, properties.historyTurns());
        List<String> lines = new ArrayList<>();
        for (int index = turns.size() - 1; index >= 0 && lines.size() < maxTurns; index--) {
            String text = turns.get(index) == null ? null : turns.get(index).user();
            if (text == null || text.isBlank()) {
                continue;
            }
            lines.add("用户：" + clip(text.strip(), 300));
        }
        Collections.reverse(lines);
        return String.join("\n", lines);
    }

    private boolean allowedModule(String moduleCode, DataScope scope) {
        if (scope.admin()) {
            return true;
        }
        return moduleCode != null && scope.modules().contains(moduleCode);
    }

    private void logSummary(long userId, long conversationId, int existingCount, int candidateCount, int injectedCount,
                            MetricRetrievalTrace trace) {
        log.info("指标知识准备完成 userId={} conversationId={} existing={} candidates={} newInjected={} "
                        + "extractionMs={} esMs={} rerankMs={} totalMs={} warnings={}",
                userId, conversationId, existingCount, candidateCount, injectedCount, trace.extractionMillis(),
                trace.esMillis(), trace.rerankMillis(), trace.totalMillis(), trace.warnings().size());
    }

    private static String clip(String value, int max) {
        return value.length() <= max ? value : value.substring(0, max);
    }

    private static Long parseLong(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException error) {
            return null;
        }
    }

    private static long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        if (message == null) {
            return error.getClass().getSimpleName();
        }
        return message.length() > 200 ? message.substring(0, 200) : message;
    }

    @Override
    public void close() {
        executor.shutdownNow();
    }

    private record SchemaOutcome(AuthorizedSchemaSnapshot snapshot, AuthorizedSchemaSnapshot catalog, boolean failed) {
    }

    private record RevalidationOutcome(Map<Long, MetricDefinition> current, boolean failed) {
    }

    private record RawAndExtraction(RawOutcome raw, ExtractionOutcome extraction) {
    }

    private record RawOutcome(SearchResult<MetricCandidate> result, String error, long elapsedMillis) {
    }

    private record ExtractionOutcome(MetricExtraction extraction, boolean succeeded, String error,
                                     long elapsedMillis) {
    }

    private record ExpansionOutcome(List<MetricRetrievalTrace.RouteTrace> routes,
                                    Map<String, SearchResult<MetricCandidate>> results, long elapsedMillis) {
    }

    private record InjectionOutcome(List<MetricRetrievalTrace.ScoredTrace> scores, boolean rerankCalled,
                                    boolean rerankSucceeded, String rerankError, long rerankMillis,
                                    List<Long> injectedIds, boolean incompleteLoad, List<Long> invalidIds) {
        private InjectionOutcome(List<MetricRetrievalTrace.ScoredTrace> scores, boolean rerankCalled,
                                 boolean rerankSucceeded, String rerankError, long rerankMillis,
                                 List<Long> injectedIds) {
            this(scores, rerankCalled, rerankSucceeded, rerankError, rerankMillis, injectedIds, false, List.of());
        }

        private InjectionOutcome(List<MetricRetrievalTrace.ScoredTrace> scores, boolean rerankCalled,
                                 boolean rerankSucceeded, String rerankError, long rerankMillis,
                                 List<Long> injectedIds, boolean incompleteLoad) {
            this(scores, rerankCalled, rerankSucceeded, rerankError, rerankMillis, injectedIds, incompleteLoad,
                    List.of());
        }
    }

    private record LoadOutcome(List<Long> injectedIds, boolean incomplete, List<Long> invalidIds) {
        private LoadOutcome(List<Long> injectedIds, boolean incomplete) {
            this(injectedIds, incomplete, List.of());
        }
    }

    private record RerankOutcome(Map<Long, Double> scores, String error, boolean called) {
    }

    private static final class MutableCandidate {
        private final Long id;
        private String name;
        private List<String> aliases = List.of();
        private String description;
        private List<String> keywords = List.of();
        private Integer version;
        private final List<MetricRetrievalTrace.Provenance> provenances = new ArrayList<>();

        private MutableCandidate(Long id) {
            this.id = id;
        }
    }

    private record ScoredCandidate(MutableCandidate candidate, double score) {
    }

}
