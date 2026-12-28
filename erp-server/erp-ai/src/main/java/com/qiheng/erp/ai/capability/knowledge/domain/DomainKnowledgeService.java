package com.qiheng.erp.ai.capability.knowledge.domain;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiDomainChunk;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiDomainDocument;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainChunkMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainDocumentMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.Message;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 领域知识准备、会话 Map 合并、父块升级、版本复核和按 ID 补读的协调服务。
 *
 * <p>文本解析、网络检索与提示词渲染分别由独立类负责；这里只做可信数据校验、分组升级、
 * 状态顺序维护和降级，不把状态塞入指标层。</p>
 */
public final class DomainKnowledgeService {

    private static final Logger log = LoggerFactory.getLogger(DomainKnowledgeService.class);
    private static final String NOTICE_NO_NEW = "本轮未新增领域知识。";
    private static final String NOTICE_RETRIEVAL_UNAVAILABLE = "领域知识检索服务暂不可用，未能补充领域知识，请稍后重试。";
    private static final String NOTICE_RERANK_UNAVAILABLE = "领域知识评分暂不可用，请稍后重试。";
    private static final String NOTICE_STORE_UNAVAILABLE = "暂时无法核实会话中的领域知识，本轮未使用历史知识。";
    private static final String NOTICE_LOAD_FAILED = "领域知识正文暂时无法核实，本轮未新增领域知识。";
    private static final int MAX_READ_BLOCKS = 5;

    private final AiDomainKnowledgeProperties properties;
    private final AiDomainDocumentMapper documentMapper;
    private final AiDomainChunkMapper chunkMapper;
    private final DomainQueryRewriter rewriter;
    private final DomainRetrievalService retrievalService;
    private final ObjectMapper mapper;

    public DomainKnowledgeService(AiDomainKnowledgeProperties properties, AiDomainDocumentMapper documentMapper,
                                  AiDomainChunkMapper chunkMapper, DomainQueryRewriter rewriter,
                                  DomainRetrievalService retrievalService, ObjectMapper mapper) {
        this.properties = properties;
        this.documentMapper = documentMapper;
        this.chunkMapper = chunkMapper;
        this.rewriter = rewriter;
        this.retrievalService = retrievalService;
        this.mapper = mapper;
    }

    /**
     * 正常新用户轮准备领域知识。
     *
     * @param question       当前用户原始问题
     * @param recentMessages 检查点近期消息（仅用于已完成轮次判断与改写）
     * @param existingRaw    State 中 domainKnowledge 原始值
     * @param trigger        触发源（user_turn / tool）
     * @param forceSearch    是否强制检索
     * @return 合并后的 Map、运行时上下文与结构化轨迹
     */
    public DomainTurnResult prepareTurn(String question, List<Message> recentMessages, Object existingRaw,
                                        String trigger, boolean forceSearch) {
        long started = System.nanoTime();
        Map<Long, DomainKnowledgeBlock> existing = DomainContextState.read(existingRaw, mapper);
        List<String> warnings = new ArrayList<>();
        List<String> notices = new ArrayList<>();
        RevalidationResult revalidation;
        try {
            revalidation = revalidate(existing);
        } catch (DomainStoreUnavailableException error) {
            log.warn("领域知识会话状态复核不可用 errorType={}",
                    error.getCause() == null ? error.getClass().getSimpleName()
                            : error.getCause().getClass().getSimpleName());
            DomainKnowledgeRuntime unavailable = DomainKnowledgeRuntime.unavailable(
                    DomainKnowledgeRuntime.AGENT_MAIN, List.of(NOTICE_STORE_UNAVAILABLE));
            DomainTurnTrace trace = new DomainTurnTrace(trigger, null, null, List.of(), List.of(), List.of(),
                    Map.of(), List.of(), 0, 0, List.of(NOTICE_STORE_UNAVAILABLE), elapsed(started));
            return new DomainTurnResult(Map.of(), unavailable, trace);
        }
        Map<Long, DomainKnowledgeBlock> current = revalidation.current();
        if (revalidation.removed() > 0) {
            warnings.add("会话领域知识有 " + revalidation.removed() + " 个块因失效版本或删除被剔除");
        }
        List<String> knownTopics = current.values().stream().map(DomainKnowledgeBlock::title)
                .filter(title -> title != null && !title.isBlank()).distinct().toList();
        int historyTurns = rewriter.completedTurns(recentMessages, question == null ? "" : question.strip(),
                properties.query().historyTurns()).size();
        DomainQueryDecision decision = rewriter.rewrite(question, recentMessages, knownTopics, forceSearch);
        DomainRetrievalResult retrieval = retrievalService.retrieve(decision, question, trigger,
                current.keySet(), historyTurns, knownTopics.size());
        if (!decision.needRetrieval()) {
            DomainKnowledgeRuntime runtime = runtime(orderBlocks(current), List.of(), true, Set.of(), Set.of(),
                    Set.of());
            DomainTurnTrace trace = new DomainTurnTrace(trigger, decision, retrieval.trace(), List.of(), List.of(),
                    List.of(), Map.of(), List.of(), historyTurns, knownTopics.size(), warnings, elapsed(started));
            return new DomainTurnResult(runtime.blocks(), runtime, trace);
        }
        if (retrieval.unavailable()) {
            notices.add(NOTICE_RETRIEVAL_UNAVAILABLE);
            DomainKnowledgeRuntime runtime = runtime(orderBlocks(current), notices, true, Set.of(), Set.of(),
                    Set.of());
            warnings.addAll(retrieval.warnings());
            DomainTurnTrace trace = new DomainTurnTrace(trigger, decision, retrieval.trace(), List.of(), List.of(),
                    retrieval.rehitIds(), Map.of(), List.of(), historyTurns, knownTopics.size(), warnings,
                    elapsed(started));
            return new DomainTurnResult(runtime.blocks(), runtime, trace);
        }
        if (retrieval.rerankAllFailed()) {
            notices.add(NOTICE_RERANK_UNAVAILABLE);
            DomainKnowledgeRuntime runtime = runtime(orderBlocks(current), notices, true, Set.of(), Set.of(),
                    Set.of());
            warnings.addAll(retrieval.warnings());
            DomainTurnTrace trace = new DomainTurnTrace(trigger, decision, retrieval.trace(), List.of(), List.of(),
                    retrieval.rehitIds(), Map.of(), List.of(), historyTurns, knownTopics.size(), warnings,
                    elapsed(started));
            return new DomainTurnResult(runtime.blocks(), runtime, trace);
        }
        MergeOutcome merge;
        try {
            merge = mergePassed(current, retrieval, warnings);
        } catch (DomainStoreUnavailableException error) {
            log.warn("领域知识正文回查不可用");
            notices.add(NOTICE_LOAD_FAILED);
            DomainKnowledgeRuntime runtime = runtime(orderBlocks(current), notices, true, Set.of(), Set.of(),
                    Set.of());
            warnings.addAll(retrieval.warnings());
            DomainTurnTrace trace = new DomainTurnTrace(trigger, decision, retrieval.trace(), List.of(), List.of(),
                    retrieval.rehitIds(), Map.of(), List.of(), historyTurns, knownTopics.size(), warnings,
                    elapsed(started));
            return new DomainTurnResult(runtime.blocks(), runtime, trace);
        }
        warnings.addAll(retrieval.warnings());
        warnings.addAll(merge.warnings());
        if (!merge.invalidCandidateIds().isEmpty()) {
            warnings.add("领域检索有 " + merge.invalidCandidateIds().size() + " 个候选未通过 MySQL 版本核实：" +
                    merge.invalidCandidateIds());
        }
        boolean addedAny = !merge.addedBlocks().isEmpty() || !merge.upgradedIds().isEmpty();
        if (!addedAny && retrieval.passedIds().isEmpty()) {
            notices.add(NOTICE_NO_NEW);
        } else if (!addedAny && !merge.invalidCandidateIds().isEmpty()) {
            notices.add(NOTICE_NO_NEW);
        }
        DomainKnowledgeRuntime runtime = runtime(merge.orderedBlocks(), notices, true, merge.addedIds(),
                merge.upgradedIds(), merge.rehitBlockIds());
        runtime.recordUpgradeMapping(merge.upgradedChildToParent());
        DomainTurnTrace trace = new DomainTurnTrace(trigger, decision, retrieval.trace(),
                List.copyOf(merge.addedIds()), List.copyOf(merge.upgradedIds()), retrieval.rehitIds(),
                merge.coverageByParent(), merge.invalidCandidateIds(), historyTurns, knownTopics.size(),
                List.copyOf(warnings), elapsed(started));
        return new DomainTurnResult(runtime.blocks(), runtime, trace);
    }

    /**
     * 工具主动搜索入口：强制检索，复用改写/四路/评分/升级；历史命中也返回有效正文。
     *
     * @param query   自然语言查询
     * @param current 当前会话 Map
     * @return 更新后的 Map、返回块与轨迹；服务不可用时 updatedMap 为 null
     */
    public DomainToolOutcome searchForTool(String query, Map<Long, DomainKnowledgeBlock> current) {
        long started = System.nanoTime();
        Map<Long, DomainKnowledgeBlock> base = current == null ? Map.of() : new LinkedHashMap<>(current);
        List<String> warnings = new ArrayList<>();
        Map<Long, DomainKnowledgeBlock> verified;
        try {
            verified = revalidate(base).current();
        } catch (DomainStoreUnavailableException error) {
            DomainTurnTrace trace = new DomainTurnTrace("tool", null, null, List.of(), List.of(), List.of(),
                    Map.of(), List.of(), 0, 0, List.of(NOTICE_LOAD_FAILED), elapsed(started));
            return DomainToolOutcome.unavailable(trace, "领域知识暂时无法核实，请稍后重试");
        }
        List<String> knownTopics = verified.values().stream().map(DomainKnowledgeBlock::title)
                .filter(title -> title != null && !title.isBlank()).distinct().toList();
        DomainQueryDecision decision = rewriter.rewrite(query, List.of(), knownTopics, true);
        DomainRetrievalResult retrieval = retrievalService.retrieve(decision, query, "tool", verified.keySet(), 0,
                knownTopics.size());
        if (retrieval.unavailable()) {
            warnings.addAll(retrieval.warnings());
            DomainTurnTrace trace = new DomainTurnTrace("tool", decision, retrieval.trace(), List.of(), List.of(),
                    List.of(), Map.of(), List.of(), 0, knownTopics.size(), warnings, elapsed(started));
            return DomainToolOutcome.unavailable(trace, NOTICE_RETRIEVAL_UNAVAILABLE);
        }
        MergeOutcome merge;
        try {
            merge = mergePassed(verified, retrieval, warnings);
        } catch (DomainStoreUnavailableException error) {
            DomainTurnTrace trace = new DomainTurnTrace("tool", decision, retrieval.trace(), List.of(), List.of(),
                    retrieval.rehitIds(), Map.of(), List.of(), 0, knownTopics.size(),
                    List.of(NOTICE_LOAD_FAILED), elapsed(started));
            return DomainToolOutcome.unavailable(trace, "领域知识正文暂时无法核实，请稍后重试");
        }
        warnings.addAll(retrieval.warnings());
        warnings.addAll(merge.warnings());
        List<Long> resultIds = new ArrayList<>();
        for (Long id : merge.orderedBlocks().keySet()) {
            DomainKnowledgeBlock block = merge.orderedBlocks().get(id);
            if (merge.addedIds().contains(id) || merge.upgradedIds().contains(id)
                    || merge.rehitBlockIds().contains(id) || block != null && !block.searchable()
                    && merge.upgradedIds().contains(id)) {
                resultIds.add(id);
            }
        }
        List<DomainKnowledgeBlock> resultBlocks = new ArrayList<>();
        for (Long id : resultIds) {
            DomainKnowledgeBlock block = merge.orderedBlocks().get(id);
            if (block != null) {
                resultBlocks.add(block);
            }
        }
        String error = null;
        String message = null;
        if (retrieval.rerankAllFailed()) {
            warnings.add(NOTICE_RERANK_UNAVAILABLE);
            if (resultBlocks.isEmpty()) {
                error = NOTICE_RERANK_UNAVAILABLE;
            }
        } else if (resultBlocks.isEmpty()) {
            message = "未找到相关领域知识";
        }
        DomainTurnTrace trace = new DomainTurnTrace("tool", decision, retrieval.trace(),
                List.copyOf(merge.addedIds()), List.copyOf(merge.upgradedIds()), retrieval.rehitIds(),
                merge.coverageByParent(), merge.invalidCandidateIds(), 0, knownTopics.size(),
                List.copyOf(warnings), elapsed(started));
        return new DomainToolOutcome(merge.orderedBlocks(), List.copyOf(resultBlocks), trace,
                List.copyOf(warnings), message, error, false, merge.upgradedChildToParent());
    }

    /**
     * 恢复运行或人工审批继续时仅复核会话已有块，不重新判断或检索。
     */
    public DomainTurnResult revalidateOnly(Object existingRaw) {
        Map<Long, DomainKnowledgeBlock> existing = DomainContextState.read(existingRaw, mapper);
        try {
            RevalidationResult revalidation = revalidate(existing);
            DomainKnowledgeRuntime runtime = runtime(revalidation.current(), List.of(), true, Set.of(), Set.of(),
                    Set.of());
            return new DomainTurnResult(runtime.blocks(), runtime, null);
        } catch (DomainStoreUnavailableException error) {
            DomainKnowledgeRuntime unavailable = DomainKnowledgeRuntime.unavailable(
                    DomainKnowledgeRuntime.AGENT_MAIN, List.of(NOTICE_STORE_UNAVAILABLE));
            return new DomainTurnResult(Map.of(), unavailable, null);
        }
    }

    /**
     * 按 ID 批量补读当前会话已有或提示的块；不调用 ES、向量化和评分。
     *
     * @param requestedIds 请求块 ID，最多 5 个非空唯一正整数
     * @param sessionMap   当前会话 Map
     * @param runtime      当前运行上下文，可解析本轮升级映射
     * @return 有效块与无效 ID 列表
     */
    public DomainReadResult readBlocks(List<Long> requestedIds, Map<Long, DomainKnowledgeBlock> sessionMap,
                                       DomainKnowledgeRuntime runtime) {
        if (requestedIds == null || requestedIds.isEmpty()) {
            return new DomainReadResult(List.of(), List.of(), "blockIds 不能为空");
        }
        if (requestedIds.size() > MAX_READ_BLOCKS) {
            return new DomainReadResult(List.of(), List.of(), "blockIds 一次最多 " + MAX_READ_BLOCKS + " 个");
        }
        Set<Long> unique = new LinkedHashSet<>();
        for (Long id : requestedIds) {
            if (id == null || id <= 0) {
                return new DomainReadResult(List.of(), List.of(), "blockIds 必须为正整数");
            }
            if (!unique.add(id)) {
                return new DomainReadResult(List.of(), List.of(), "blockIds 不能包含重复 ID");
            }
        }
        Map<Long, DomainKnowledgeBlock> session = sessionMap == null ? Map.of() : sessionMap;
        Map<Long, Long> resolved = new LinkedHashMap<>();
        List<Long> invalid = new ArrayList<>();
        for (Long requested : unique) {
            // 先按当前会话已有块判断，后续再对已升级子块做父块映射。
            Long effective = requested;
            if (!session.containsKey(effective) && runtime != null) {
                Long upgraded = runtime.mapUpgradedParent(requested);
                if (upgraded != null) {
                    effective = upgraded;
                }
            }
            if (!session.containsKey(effective)) {
                invalid.add(requested);
            } else {
                resolved.put(requested, effective);
            }
        }
        // 允许把历史对话中已升级的旧子块 ID 映射到当前会话中的完整父块。
        if (!invalid.isEmpty()) {
            Map<Long, AiDomainChunk> staleRows;
            try {
                staleRows = loadValidChunkRows(invalid);
            } catch (DomainStoreUnavailableException error) {
                return new DomainReadResult(List.of(), List.of(), "领域知识暂时无法核实，请稍后重试");
            }
            List<Long> stillInvalid = new ArrayList<>();
            for (Long requested : invalid) {
                AiDomainChunk stale = staleRows.get(requested);
                Long parentId = stale == null ? null : stale.getParentId();
                DomainKnowledgeBlock parent = parentId == null ? null : session.get(parentId);
                if (parentId != null && parent != null && !parent.searchable()
                        && parent.documentId() == stale.getDocumentId()) {
                    resolved.put(requested, parentId);
                    if (runtime != null) {
                        runtime.recordUpgradeMapping(Map.of(requested, parentId));
                    }
                } else {
                    stillInvalid.add(requested);
                }
            }
            invalid = stillInvalid;
        }
        if (resolved.isEmpty()) {
            return new DomainReadResult(List.of(), List.copyOf(invalid),
                    "请求的块不在当前会话中或已失效，请重新搜索");
        }
        Map<Long, AiDomainChunk> rows;
        Map<Long, AiDomainDocument> docs;
        try {
            rows = loadValidChunkRows(resolved.values());
            docs = loadDocuments(rows.values());
        } catch (DomainStoreUnavailableException error) {
            return new DomainReadResult(List.of(), List.copyOf(invalid), "领域知识暂时无法核实，请稍后重试");
        }
        List<DomainKnowledgeBlock> blocks = new ArrayList<>();
        List<Long> invalidAll = new ArrayList<>(invalid);
        Set<Long> seenEffective = new LinkedHashSet<>();
        for (Map.Entry<Long, Long> entry : resolved.entrySet()) {
            Long requested = entry.getKey();
            Long effective = entry.getValue();
            if (!seenEffective.add(effective)) {
                continue;
            }
            DomainKnowledgeBlock stored = session.get(effective);
            AiDomainChunk row = rows.get(effective);
            if (!validStoredBlock(stored, row, docs) || !Objects.equals(stored.contentHash(), row.getContentHash())
                    || !Objects.equals(stored.parentId(), row.getParentId())
                    || !Objects.equals(stored.searchable(), row.getSearchable() != null && row.getSearchable() == 1)
                    || stored.documentVersion() != docs.get(row.getDocumentId()).getVersion()) {
                invalidAll.add(requested);
                continue;
            }
            blocks.add(blockFromRow(row, docs.get(row.getDocumentId()).getVersion()));
        }
        if (blocks.isEmpty()) {
            return new DomainReadResult(List.of(), List.copyOf(invalidAll),
                    "请求的块版本已变化或失效，请重新搜索");
        }
        return new DomainReadResult(List.copyOf(blocks), List.copyOf(invalidAll), null);
    }

    private MergeOutcome mergePassed(Map<Long, DomainKnowledgeBlock> current, DomainRetrievalResult retrieval,
                                    List<String> warnings) {
        List<DomainRetrievedCandidate> passed = retrieval.passedCandidates();
        Set<Long> loadIds = new LinkedHashSet<>();
        for (DomainRetrievedCandidate candidate : passed) {
            loadIds.add(candidate.id());
            if (candidate.parentId() != null) {
                loadIds.add(candidate.parentId());
            }
        }
        Map<Long, AiDomainChunk> rows = loadIds.isEmpty() ? Map.of() : loadValidChunkRows(loadIds);
        Map<Long, AiDomainDocument> docs = loadDocuments(rows.values());
        List<Long> invalid = new ArrayList<>();
        Map<Long, LoadedCandidate> validNew = new LinkedHashMap<>();
        for (DomainRetrievedCandidate candidate : passed) {
            AiDomainChunk row = rows.get(candidate.id());
            AiDomainDocument document = row == null ? null : docs.get(row.getDocumentId());
            if (row == null || !validDocument(document) || row.getSearchable() == null
                    || row.getSearchable() != 1 || row.getDocumentId() == null
                    || row.getDocumentId() != candidate.documentId()
                    || !Objects.equals(document.getEmbeddingModel(), properties.embedding().model())
                    || !Objects.equals(candidate.embeddingModel(), properties.embedding().model())
                    || !Objects.equals(row.getContentHash(), candidate.contentHash())
                    || !Objects.equals(row.getParentId(), candidate.parentId())
                    || !Objects.equals(row.getContent(), candidate.content())) {
                invalid.add(candidate.id());
                continue;
            }
            validNew.put(candidate.id(), new LoadedCandidate(blockFromRow(row, document.getVersion()),
                    candidate.finalScore()));
        }
        Map<Long, DomainKnowledgeBlock> working = new LinkedHashMap<>(current);
        Set<Long> addedIds = new LinkedHashSet<>();
        Set<Long> upgradedIds = new LinkedHashSet<>();
        Map<Long, Double> coverageByParent = new LinkedHashMap<>();
        Map<Long, Double> scores = new HashMap<>();
        Map<Long, Long> upgradedChildToParent = new LinkedHashMap<>();
        Map<Long, List<LoadedCandidate>> byParent = new LinkedHashMap<>();
        for (LoadedCandidate loaded : validNew.values()) {
            DomainKnowledgeBlock block = loaded.block();
            if (block.parentId() == null) {
                if (!working.containsKey(block.id())) {
                    working.put(block.id(), block);
                    addedIds.add(block.id());
                    scores.put(block.id(), loaded.score());
                }
            } else {
                byParent.computeIfAbsent(block.parentId(), ignored -> new ArrayList<>()).add(loaded);
            }
        }
        for (Map.Entry<Long, List<LoadedCandidate>> entry : byParent.entrySet()) {
            long parentId = entry.getKey();
            List<LoadedCandidate> groupNew = entry.getValue();
            DomainKnowledgeBlock existingParent = working.get(parentId);
            if (existingParent != null && !existingParent.searchable()) {
                // 已存在完整父块，不再重复加入子块；重复命中由上层按重命中处理。
                continue;
            }
            Map<Long, DomainKnowledgeBlock> combinedChildren = new LinkedHashMap<>();
            for (DomainKnowledgeBlock block : working.values()) {
                if (block.searchable() && Objects.equals(block.parentId(), parentId)) {
                    combinedChildren.put(block.id(), block);
                }
            }
            for (LoadedCandidate loaded : groupNew) {
                combinedChildren.putIfAbsent(loaded.block().id(), loaded.block());
            }
            Set<Long> docIds = new LinkedHashSet<>();
            for (DomainKnowledgeBlock child : combinedChildren.values()) {
                docIds.add(child.documentId());
            }
            AiDomainChunk parentRow = rows.get(parentId);
            AiDomainDocument parentDoc = parentRow == null ? null : docs.get(parentRow.getDocumentId());
            boolean parentValid = parentRow != null && parentDoc != null && validDocument(parentDoc)
                    && parentRow.getSearchable() != null && parentRow.getSearchable() == 0
                    && parentRow.getTokenCount() != null && parentRow.getTokenCount() > 0
                    && parentRow.getContent() != null && !parentRow.getContent().isBlank()
                    && docIds.size() == 1 && docIds.contains(parentRow.getDocumentId());
            if (!parentValid) {
                warnings.add("领域知识父块 " + parentId + " 缺失、跨文档或零分母，停止升级");
                addNewChildren(working, groupNew, addedIds, scores);
                continue;
            }
            long childTokens = combinedChildren.values().stream().mapToLong(DomainKnowledgeBlock::tokenCount).sum();
            double coverage = (double) childTokens / parentRow.getTokenCount();
            coverageByParent.put(parentId, Math.min(1.0, coverage));
            boolean shouldUpgrade = parentRow.getTokenCount() <= properties.parent().shortParentTokens()
                    || coverage >= properties.parent().coverageThreshold();
            if (!shouldUpgrade) {
                addNewChildren(working, groupNew, addedIds, scores);
                continue;
            }
            DomainKnowledgeBlock parentBlock = blockFromRow(parentRow, parentDoc.getVersion());
            if (parentBlock.searchable() || parentBlock.content().isBlank()) {
                warnings.add("领域知识父块 " + parentId + " 无法得到完整有效父块，保留子块");
                addNewChildren(working, groupNew, addedIds, scores);
                continue;
            }
            Set<Long> removedChildren = new LinkedHashSet<>();
            for (DomainKnowledgeBlock block : working.values()) {
                if (block.searchable() && Objects.equals(block.parentId(), parentId)) {
                    removedChildren.add(block.id());
                }
            }
            working.entrySet().removeIf(item -> item.getValue().searchable()
                    && Objects.equals(item.getValue().parentId(), parentId));
            working.put(parentId, parentBlock);
            upgradedIds.add(parentId);
            double parentScore = groupNew.stream().mapToDouble(LoadedCandidate::score).max().orElse(0.0);
            scores.put(parentId, parentScore);
            for (Long childId : combinedChildren.keySet()) {
                if (childId != parentId) {
                    upgradedChildToParent.put(childId, parentId);
                }
            }
            for (LoadedCandidate loaded : groupNew) {
                if (!removedChildren.contains(loaded.block().id()) && working.containsKey(loaded.block().id())) {
                    // 不应发生；保留一致性。
                    working.remove(loaded.block().id());
                }
            }
        }
        Set<Long> rehitBlocks = resolveRehitBlocks(working, retrieval.rehitIds(), retrieval.trace());
        Map<Long, DomainKnowledgeBlock> ordered = orderBlocks(working, addedIds, upgradedIds, rehitBlocks, scores);
        return new MergeOutcome(ordered, addedIds, upgradedIds, rehitBlocks, coverageByParent,
                List.copyOf(invalid), List.copyOf(warnings), upgradedChildToParent);
    }

    private void addNewChildren(Map<Long, DomainKnowledgeBlock> working, List<LoadedCandidate> groupNew,
                                Set<Long> addedIds, Map<Long, Double> scores) {
        for (LoadedCandidate loaded : groupNew) {
            DomainKnowledgeBlock block = loaded.block();
            if (!working.containsKey(block.id())) {
                working.put(block.id(), block);
                addedIds.add(block.id());
                scores.put(block.id(), loaded.score());
            }
        }
    }

    private Set<Long> resolveRehitBlocks(Map<Long, DomainKnowledgeBlock> working, List<Long> rehitIds,
                                         DomainRetrievalTrace trace) {
        Set<Long> result = new LinkedHashSet<>();
        if (rehitIds == null) {
            return result;
        }
        for (Long id : rehitIds) {
            if (working.containsKey(id)) {
                result.add(id);
                continue;
            }
            if (trace != null && trace.routes() != null) {
                for (DomainRetrievalTrace.RouteTrace route : trace.routes()) {
                    for (DomainRetrievalTrace.HitTrace hit : route.hits()) {
                        if (id.equals(hit.id()) && hit.parentId() != null && working.containsKey(hit.parentId())) {
                            result.add(hit.parentId());
                        }
                    }
                }
            }
        }
        return result;
    }

    private Map<Long, DomainKnowledgeBlock> orderBlocks(Map<Long, DomainKnowledgeBlock> working,
                                                        Set<Long> addedIds, Set<Long> upgradedIds,
                                                        Set<Long> rehitIds, Map<Long, Double> scores) {
        List<DomainKnowledgeBlock> priority = new ArrayList<>();
        for (DomainKnowledgeBlock block : working.values()) {
            if (addedIds.contains(block.id()) || upgradedIds.contains(block.id())) {
                priority.add(block);
            }
        }
        priority.sort(Comparator
                .comparingDouble((DomainKnowledgeBlock block) -> -scores.getOrDefault(block.id(), 0.0))
                .thenComparingInt(DomainKnowledgeBlock::sortOrder)
                .thenComparingLong(DomainKnowledgeBlock::id));
        List<DomainKnowledgeBlock> rehit = new ArrayList<>();
        if (rehitIds != null) {
            for (DomainKnowledgeBlock block : working.values()) {
                if (rehitIds.contains(block.id()) && !addedIds.contains(block.id())
                        && !upgradedIds.contains(block.id())) {
                    rehit.add(block);
                }
            }
        }
        rehit.sort(Comparator.comparingInt(DomainKnowledgeBlock::sortOrder)
                .thenComparingLong(DomainKnowledgeBlock::id));
        LinkedHashMap<Long, DomainKnowledgeBlock> ordered = new LinkedHashMap<>();
        for (DomainKnowledgeBlock block : priority) {
            ordered.put(block.id(), block);
        }
        for (DomainKnowledgeBlock block : rehit) {
            ordered.put(block.id(), block);
        }
        for (DomainKnowledgeBlock block : working.values()) {
            if (!ordered.containsKey(block.id())) {
                ordered.put(block.id(), block);
            }
        }
        return ordered;
    }

    private Map<Long, DomainKnowledgeBlock> orderBlocks(Map<Long, DomainKnowledgeBlock> current) {
        return new LinkedHashMap<>(current);
    }

    private RevalidationResult revalidate(Map<Long, DomainKnowledgeBlock> existing) {
        if (existing.isEmpty()) {
            return new RevalidationResult(new LinkedHashMap<>(), 0);
        }
        Map<Long, AiDomainChunk> rows = loadValidChunkRows(existing.keySet());
        Map<Long, AiDomainDocument> docs = loadDocuments(rows.values());
        LinkedHashMap<Long, DomainKnowledgeBlock> current = new LinkedHashMap<>();
        int removed = 0;
        for (Map.Entry<Long, DomainKnowledgeBlock> entry : existing.entrySet()) {
            long id = entry.getKey();
            DomainKnowledgeBlock stored = entry.getValue();
            AiDomainChunk row = rows.get(id);
            AiDomainDocument document = row == null ? null : docs.get(row.getDocumentId());
            if (stored == null || row == null || !validDocument(document)
                    || !Objects.equals(document.getEmbeddingModel(), properties.embedding().model())
                    || document.getVersion() == null || stored.documentVersion() != document.getVersion()
                    || !Objects.equals(stored.documentId(), row.getDocumentId())
                    || !Objects.equals(stored.contentHash(), row.getContentHash())
                    || !Objects.equals(stored.parentId(), row.getParentId())
                    || stored.searchable() != (row.getSearchable() != null && row.getSearchable() == 1)) {
                removed++;
                continue;
            }
            current.put(id, blockFromRow(row, document.getVersion()));
        }
        // 完整父块在会话中时移除同组子块，避免重复展示。
        Set<Long> completeParents = new LinkedHashSet<>();
        for (DomainKnowledgeBlock block : current.values()) {
            if (!block.searchable()) {
                completeParents.add(block.id());
            }
        }
        if (!completeParents.isEmpty()) {
            int before = current.size();
            current.entrySet().removeIf(entry -> entry.getValue().searchable()
                    && entry.getValue().parentId() != null && completeParents.contains(entry.getValue().parentId()));
            removed += before - current.size();
        }
        return new RevalidationResult(current, removed);
    }

    private Map<Long, AiDomainChunk> loadValidChunkRows(java.util.Collection<Long> ids) {
        if (ids == null || ids.isEmpty()) {
            return Map.of();
        }
        try {
            List<AiDomainChunk> rows = chunkMapper.selectValidByIds(ids);
            Map<Long, AiDomainChunk> byId = new LinkedHashMap<>();
            for (AiDomainChunk row : rows) {
                if (row != null && row.getId() != null) {
                    byId.put(row.getId(), row);
                }
            }
            return byId;
        } catch (RuntimeException error) {
            throw new DomainStoreUnavailableException("领域知识块查询失败", error);
        }
    }

    private Map<Long, AiDomainDocument> loadDocuments(java.util.Collection<AiDomainChunk> rows) {
        Set<Long> ids = new LinkedHashSet<>();
        for (AiDomainChunk row : rows) {
            if (row != null && row.getDocumentId() != null) {
                ids.add(row.getDocumentId());
            }
        }
        if (ids.isEmpty()) {
            return Map.of();
        }
        try {
            Map<Long, AiDomainDocument> byId = new LinkedHashMap<>();
            for (AiDomainDocument document : documentMapper.selectAnyByIds(ids)) {
                if (document != null && document.getId() != null) {
                    byId.put(document.getId(), document);
                }
            }
            return byId;
        } catch (RuntimeException error) {
            throw new DomainStoreUnavailableException("领域知识文档查询失败", error);
        }
    }

    private boolean validStoredBlock(DomainKnowledgeBlock stored, AiDomainChunk row,
                                     Map<Long, AiDomainDocument> docs) {
        if (stored == null || row == null) {
            return false;
        }
        AiDomainDocument document = docs.get(row.getDocumentId());
        return validDocument(document) && document.getVersion() != null
                && stored.documentVersion() == document.getVersion();
    }

    private boolean validDocument(AiDomainDocument document) {
        return document != null && document.getStatus() != null && document.getStatus() == 1
                && document.getDeleted() != null && document.getDeleted() == 0
                && "SUCCESS".equals(document.getSyncStatus()) && document.getVersion() != null;
    }

    private DomainKnowledgeBlock blockFromRow(AiDomainChunk row, int documentVersion) {
        return new DomainKnowledgeBlock(row.getId(), row.getDocumentId(), documentVersion, row.getParentId(),
                row.getTitle(), row.getSectionPath(), row.getContent(), row.getContentHash(),
                row.getTokenCount() == null ? 0 : row.getTokenCount(),
                row.getSortOrder() == null ? 0 : row.getSortOrder(),
                row.getSearchable() != null && row.getSearchable() == 1);
    }

    private DomainKnowledgeRuntime runtime(Map<Long, DomainKnowledgeBlock> ordered, List<String> notices,
                                           boolean stateReplace, Set<Long> addedIds, Set<Long> upgradedIds,
                                           Set<Long> rehitIds) {
        return new DomainKnowledgeRuntime(DomainKnowledgeRuntime.AGENT_MAIN, ordered,
                properties.context().maxTokens(), properties.context().overflowTokens(), notices, stateReplace,
                addedIds, upgradedIds, rehitIds);
    }

    private static long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    private record RevalidationResult(Map<Long, DomainKnowledgeBlock> current, int removed) {
    }

    private record LoadedCandidate(DomainKnowledgeBlock block, double score) {
    }

    private record MergeOutcome(Map<Long, DomainKnowledgeBlock> orderedBlocks, Set<Long> addedIds,
                                Set<Long> upgradedIds, Set<Long> rehitBlockIds,
                                Map<Long, Double> coverageByParent, List<Long> invalidCandidateIds,
                                List<String> warnings, Map<Long, Long> upgradedChildToParent) {
        private Set<Long> addedBlocks() {
            return addedIds;
        }
    }
}
