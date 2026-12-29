package com.qiheng.erp.ai.capability.knowledge.process;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.common.model.ConversationTurn;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * 操作流程知识主要业务服务：前置判断/改写、五路检索、MySQL 权威回查和版本复核、会话 Map 合并。
 *
 * <p>不直接操作工具上下文、智能体 State/消息或渲染对象。</p>
 */
public final class ProcessKnowledgeService {

    private static final Logger log = LoggerFactory.getLogger(ProcessKnowledgeService.class);
    private static final String NOTICE_NO_NEW = "本轮未新增操作流程知识。";
    private static final String NOTICE_UNAVAILABLE = "操作流程知识检索服务暂不可用，未能补充操作流程知识，请稍后重试。";
    private static final String NOTICE_STORE_UNAVAILABLE = "暂时无法核实会话中的操作流程知识，本轮未使用历史知识。";

    private final AiProcessKnowledgeProperties properties;
    private final AiProcessKnowledgeMapper mapper;
    private final ProcessQueryRewriter rewriter;
    private final ProcessRetrievalService retrievalService;
    private final ObjectMapper objectMapper;

    public ProcessKnowledgeService(AiProcessKnowledgeProperties properties, AiProcessKnowledgeMapper mapper,
                                   ProcessQueryRewriter rewriter, ProcessRetrievalService retrievalService,
                                   ObjectMapper objectMapper) {
        this.properties = properties;
        this.mapper = mapper;
        this.rewriter = rewriter;
        this.retrievalService = retrievalService;
        this.objectMapper = objectMapper;
    }

    /**
     * 新用户轮进入 Planner 前准备操作流程知识。
     */
    public ProcessTurnResult prepareTurn(String question, List<ConversationTurn> recentTurns, Object existingRaw,
                                         String trigger, boolean forceSearch) {
        long started = System.nanoTime();
        Map<Long, ProcessKnowledge> existing = ProcessContextState.read(existingRaw, objectMapper);
        List<String> warnings = new ArrayList<>();
        List<String> notices = new ArrayList<>();
        Revalidation revalidation;
        try {
            revalidation = revalidate(existing);
        } catch (RuntimeException error) {
            log.warn("流程知识会话状态复核不可用 errorType={}", error.getClass().getSimpleName());
            ProcessTurnTrace trace = new ProcessTurnTrace(trigger, null, null, List.of(), List.of(), List.of(),
                    List.of(NOTICE_STORE_UNAVAILABLE), elapsed(started));
            return result(Map.of(), Map.of(), Set.of(), Set.of(), List.of(NOTICE_STORE_UNAVAILABLE), false, trace);
        }
        Map<Long, ProcessKnowledge> current = revalidation.current();
        Map<Long, ProcessKnowledge> existingContext = new LinkedHashMap<>(current);
        if (revalidation.removed() > 0) {
            warnings.add("会话操作流程知识有 " + revalidation.removed() + " 条因失效版本、停用或删除被剔除");
        }
        ProcessQueryDecision decision = rewriter.rewrite(question, recentTurns == null ? List.of() : recentTurns,
                forceSearch);
        ProcessRetrievalResult retrieval = retrievalService.retrieve(decision, question, trigger,
                visibleVersions(current));
        if (!decision.needRetrieval()) {
            ProcessTurnTrace trace = new ProcessTurnTrace(trigger, decision, retrieval.trace(), List.of(), List.of(),
                    List.of(), warnings, elapsed(started));
            return result(existingContext, current, Set.of(), Set.of(), List.of(), true, trace);
        }
        if (retrieval.unavailable()) {
            warnings.addAll(retrieval.warnings());
            notices.add(NOTICE_UNAVAILABLE);
            ProcessTurnTrace trace = new ProcessTurnTrace(trigger, decision, retrieval.trace(), List.of(),
                    retrieval.rehitIds(), List.of(), warnings, elapsed(started));
            return result(existingContext, current, Set.of(), Set.of(), notices, true, trace);
        }
        warnings.addAll(retrieval.warnings());
        LoadOutcome load;
        try {
            load = loadPassed(retrieval.passed(), current, warnings);
        } catch (RuntimeException error) {
            warnings.add("流程知识正文回查失败");
            notices.add(NOTICE_STORE_UNAVAILABLE);
            ProcessTurnTrace trace = new ProcessTurnTrace(trigger, decision, retrieval.trace(), List.of(),
                    retrieval.rehitIds(), List.of(), warnings, elapsed(started));
            return result(existingContext, current, Set.of(), Set.of(), notices, true, trace);
        }
        if (load.added().isEmpty() && !load.invalidIds().isEmpty()) {
            warnings.add("流程检索有 " + load.invalidIds().size() + " 个候选未通过 MySQL 版本或状态核实");
        }
        if (load.added().isEmpty()) {
            notices.add(NOTICE_NO_NEW);
        }
        Map<Long, ProcessKnowledge> merged = new LinkedHashMap<>();
        for (ProcessKnowledge knowledge : load.added()) {
            merged.put(knowledge.id(), knowledge);
        }
        merged.putAll(current);
        List<Long> addedIds = load.added().stream().map(ProcessKnowledge::id).toList();
        ProcessTurnTrace trace = new ProcessTurnTrace(trigger, decision, retrieval.trace(), addedIds,
                retrieval.rehitIds(), load.invalidIds(), warnings, elapsed(started));
        return result(existingContext, merged, new LinkedHashSet<>(addedIds), Set.copyOf(load.invalidIds()), notices,
                true, trace);
    }

    /** 恢复运行或人工确认继续时只复核会话已有流程知识，不重新判断或检索。 */
    public ProcessTurnResult revalidateOnly(Object existingRaw) {
        long started = System.nanoTime();
        Map<Long, ProcessKnowledge> existing = ProcessContextState.read(existingRaw, objectMapper);
        try {
            Revalidation revalidation = revalidate(existing);
            Map<Long, ProcessKnowledge> current = revalidation.current();
            ProcessTurnTrace trace = new ProcessTurnTrace("revalidate", null, null, List.of(), List.of(),
                    List.of(), List.of(), elapsed(started));
            return result(current, current, Set.of(), Set.of(), List.of(), true, trace);
        } catch (RuntimeException error) {
            log.warn("流程知识恢复复核不可用 errorType={}", error.getClass().getSimpleName());
            ProcessTurnTrace trace = new ProcessTurnTrace("revalidate", null, null, List.of(), List.of(),
                    List.of(), List.of(NOTICE_STORE_UNAVAILABLE), elapsed(started));
            return result(Map.of(), Map.of(), Set.of(), Set.of(), List.of(NOTICE_STORE_UNAVAILABLE), false, trace);
        }
    }

    private Revalidation revalidate(Map<Long, ProcessKnowledge> existing) {
        if (existing.isEmpty()) {
            return new Revalidation(new LinkedHashMap<>(), 0);
        }
        List<AiProcessKnowledge> rows = mapper.selectAnyByIds(existing.keySet());
        Map<Long, AiProcessKnowledge> byId = new LinkedHashMap<>();
        for (AiProcessKnowledge row : rows) {
            if (row != null && row.getId() != null) {
                byId.put(row.getId(), row);
            }
        }
        Map<Long, ProcessKnowledge> current = new LinkedHashMap<>();
        int removed = 0;
        for (Map.Entry<Long, ProcessKnowledge> entry : existing.entrySet()) {
            AiProcessKnowledge row = byId.get(entry.getKey());
            if (row == null || row.getStatus() == null || row.getStatus() != 1
                    || row.getVersion() == null || row.getVersion() < 1) {
                removed++;
                continue;
            }
            ProcessKnowledge refreshed = ProcessContextState.fromEntity(row);
            ProcessKnowledge previous = entry.getValue();
            if (previous == null || previous.version() != refreshed.version()) {
                log.info("会话流程知识按最新版本刷新 id={} previousVersion={} currentVersion={}", entry.getKey(),
                        previous == null ? null : previous.version(), refreshed.version());
            }
            current.put(refreshed.id(), refreshed);
        }
        return new Revalidation(current, removed);
    }

    private LoadOutcome loadPassed(List<ProcessRetrievedCandidate> passed, Map<Long, ProcessKnowledge> current,
                                   List<String> warnings) {
        if (passed.isEmpty()) {
            return new LoadOutcome(List.of(), List.of());
        }
        List<Long> ids = passed.stream().map(ProcessRetrievedCandidate::id).toList();
        List<AiProcessKnowledge> rows = mapper.selectAnyByIds(ids);
        Map<Long, AiProcessKnowledge> byId = new LinkedHashMap<>();
        for (AiProcessKnowledge row : rows) {
            if (row != null && row.getId() != null) {
                byId.put(row.getId(), row);
            }
        }
        List<ProcessKnowledge> added = new ArrayList<>();
        List<Long> invalid = new ArrayList<>();
        for (ProcessRetrievedCandidate candidate : passed) {
            AiProcessKnowledge row = byId.get(candidate.id());
            if (row == null || row.getStatus() == null || row.getStatus() != 1
                    || !Objects.equals(row.getKnowledgeType(), candidate.knowledgeType())
                    || !Objects.equals(row.getVersion(), candidate.version())) {
                warnings.add("流程候选未通过 MySQL 状态或版本核实：" + candidate.id());
                invalid.add(candidate.id());
                continue;
            }
            ProcessKnowledge knowledge = ProcessContextState.fromEntity(row);
            ProcessKnowledge existing = current.get(knowledge.id());
            if (existing != null && existing.version() == knowledge.version()) {
                continue;
            }
            added.add(knowledge);
        }
        return new LoadOutcome(List.copyOf(added), List.copyOf(invalid));
    }

    private Map<Long, Integer> visibleVersions(Map<Long, ProcessKnowledge> current) {
        Map<Long, Integer> visible = new LinkedHashMap<>();
        current.forEach((id, knowledge) -> visible.put(id, knowledge.version()));
        return visible;
    }

    private ProcessTurnResult result(Map<Long, ProcessKnowledge> existingContext,
                                     Map<Long, ProcessKnowledge> context, Set<Long> addedIds,
                                     Set<Long> invalidIds, List<String> notices, boolean stateReplace,
                                     ProcessTurnTrace trace) {
        return new ProcessTurnResult(existingContext, context, addedIds, invalidIds, notices, stateReplace,
                properties.context().maxTokens(), properties.context().overflowTokens(), trace);
    }

    private static long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    private record Revalidation(Map<Long, ProcessKnowledge> current, int removed) {
    }

    private record LoadOutcome(List<ProcessKnowledge> added, List<Long> invalidIds) {
    }
}
