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
        for (Map.Entry<Long, ProcessKnowledge> entry : current.entrySet()) {
            ProcessKnowledge present = merged.get(entry.getKey());
            if (present == null || entry.getValue().version() > present.version()) {
                // 并发复核窗口内以版本更高者为准，避免旧版本覆盖本轮刚取到的新版本。
                merged.put(entry.getKey(), entry.getValue());
            }
        }
        List<Long> addedIds = load.added().stream().map(ProcessKnowledge::id).toList();
        ProcessTurnTrace trace = new ProcessTurnTrace(trigger, decision, retrieval.trace(), addedIds,
                retrieval.rehitIds(), load.invalidIds(), warnings, elapsed(started));
        return result(existingContext, merged, new LinkedHashSet<>(addedIds), Set.copyOf(load.invalidIds()), notices,
                true, trace);
    }

    /**
     * 搜索工具只读检索入口：支持自然语言/流程操作名称与按知识 ID 补读。
     *
     * <p>按当前智能体实际可见版本过滤：同版本进入重命中，新版本或未展示版本返回完整正文；
     * 不修改 processContext，只返回本次需要展示给模型的结果。</p>
     *
     * @param query           自然语言问题、流程名称、操作名称或 ID
     * @param knowledgeIds    可选的按 ID 补读列表
     * @param processNames    可选的显式流程名称
     * @param operationNames  可选的显式操作名称
     * @param visibleVersions 当前智能体实际可见的流程知识 ID 与版本
     */
    public ProcessToolOutcome searchForTool(String query, List<Long> knowledgeIds, List<String> processNames,
                                            List<String> operationNames, Map<Long, Integer> visibleVersions) {
        Map<Long, Integer> visible = visibleVersions == null ? Map.of() : visibleVersions;
        try {
            List<Long> ids = cleanIds(knowledgeIds);
            if (!ids.isEmpty()) {
                return queryByIds(ids, visible);
            }
            String normalized = query == null ? "" : query.strip();
            List<String> processList = ProcessQueryDecision.cleanNames(processNames, 10, 64);
            List<String> operationList = ProcessQueryDecision.cleanNames(operationNames, 10, 64);
            if (normalized.isEmpty() && (!processList.isEmpty() || !operationList.isEmpty())) {
                // 允许只提供流程/操作名称触发精确检索，用名称拼接作为检索原文。
                List<String> parts = new ArrayList<>();
                parts.addAll(processList);
                parts.addAll(operationList);
                normalized = String.join(" ", parts);
            }
            if (normalized.isEmpty()) {
                return new ProcessToolOutcome(List.of(), List.of(), List.of(), "缺少检索问题、流程/操作名称或知识 ID",
                        List.of());
            }
            ProcessQueryDecision decision;
            if (!processList.isEmpty() || !operationList.isEmpty()) {
                decision = ProcessQueryDecision.retrieve(normalized, processList, operationList, false, null,
                        "tool", 0, 0);
            } else {
                decision = rewriter.rewrite(normalized, List.of(), true);
            }
            if (!decision.needRetrieval()) {
                return new ProcessToolOutcome(List.of(), List.of(), List.of(), null, List.of());
            }
            ProcessRetrievalResult retrieval = retrievalService.retrieve(decision, normalized, "tool", visible);
            List<String> warnings = new ArrayList<>(retrieval.warnings());
            if (retrieval.unavailable()) {
                return new ProcessToolOutcome(List.of(), retrieval.rehitIds(), List.of(), "流程知识检索服务暂不可用",
                        warnings);
            }
            List<ProcessKnowledge> documents = new ArrayList<>();
            List<Long> rehit = new ArrayList<>();
            List<Long> invalid = new ArrayList<>();
            List<ProcessRetrievedCandidate> passed = retrieval.passed();
            Set<Long> lookupIds = new LinkedHashSet<>();
            for (ProcessRetrievedCandidate candidate : passed) {
                lookupIds.add(candidate.id());
            }
            // rehit 也按 MySQL 权威版本复核，避免 ES 旧版本在 MySQL 已升级时被误判为已展示。
            lookupIds.addAll(retrieval.rehitIds());
            Map<Long, AiProcessKnowledge> byId = new LinkedHashMap<>();
            if (!lookupIds.isEmpty()) {
                for (AiProcessKnowledge row : mapper.selectAnyByIds(lookupIds)) {
                    if (row != null && row.getId() != null) {
                        byId.put(row.getId(), row);
                    }
                }
            }
            Set<Long> documentIds = new LinkedHashSet<>();
            for (ProcessRetrievedCandidate candidate : passed) {
                AiProcessKnowledge row = byId.get(candidate.id());
                if (row == null || row.getStatus() == null || row.getStatus() != 1
                        || !Objects.equals(row.getKnowledgeType(), candidate.knowledgeType())) {
                    warnings.add("流程候选未通过 MySQL 状态核实：" + candidate.id());
                    invalid.add(candidate.id());
                    continue;
                }
                if (!Objects.equals(row.getVersion(), candidate.version())) {
                    // ES 候选版本滞后时以 MySQL 当前权威版本为准，不误判为失效。
                    warnings.add("流程候选版本已更新，使用 MySQL 权威版本：" + candidate.id());
                }
                Integer shown = visible.get(row.getId());
                if (shown != null && shown == row.getVersion()) {
                    rehit.add(row.getId());
                    continue;
                }
                if (documentIds.add(row.getId())) {
                    documents.add(ProcessContextState.fromEntity(row));
                }
            }
            for (Long rehitId : retrieval.rehitIds()) {
                AiProcessKnowledge row = byId.get(rehitId);
                if (row == null || row.getStatus() == null || row.getStatus() != 1
                        || row.getVersion() == null || row.getVersion() < 1) {
                    invalid.add(rehitId);
                    continue;
                }
                Integer shown = visible.get(rehitId);
                if (shown != null && shown == row.getVersion()) {
                    rehit.add(rehitId);
                } else if (documentIds.add(rehitId)) {
                    warnings.add("流程重命中版本已变化，使用 MySQL 权威版本：" + rehitId);
                    documents.add(ProcessContextState.fromEntity(row));
                }
            }
            return new ProcessToolOutcome(documents, rehit, invalid, null, warnings);
        } catch (RuntimeException error) {
            log.warn("流程知识工具检索异常 errorType={}", error.getClass().getSimpleName());
            return new ProcessToolOutcome(List.of(), List.of(), List.of(), "流程知识检索异常", List.of());
        }
    }

    private ProcessToolOutcome queryByIds(List<Long> ids, Map<Long, Integer> visible) {
        List<AiProcessKnowledge> rows = mapper.selectAnyByIds(ids);
        Map<Long, AiProcessKnowledge> byId = new LinkedHashMap<>();
        for (AiProcessKnowledge row : rows) {
            if (row != null && row.getId() != null) {
                byId.put(row.getId(), row);
            }
        }
        List<ProcessKnowledge> documents = new ArrayList<>();
        List<Long> rehit = new ArrayList<>();
        List<Long> invalid = new ArrayList<>();
        for (Long id : ids) {
            AiProcessKnowledge row = byId.get(id);
            if (row == null || row.getStatus() == null || row.getStatus() != 1
                    || row.getVersion() == null || row.getVersion() < 1) {
                invalid.add(id);
                continue;
            }
            Integer shown = visible.get(id);
            if (shown != null && shown == row.getVersion()) {
                rehit.add(id);
                continue;
            }
            documents.add(ProcessContextState.fromEntity(row));
        }
        return new ProcessToolOutcome(documents, rehit, invalid, null, List.of());
    }

    private List<Long> cleanIds(List<Long> knowledgeIds) {
        if (knowledgeIds == null || knowledgeIds.isEmpty()) {
            return List.of();
        }
        Set<Long> result = new LinkedHashSet<>();
        for (Long id : knowledgeIds) {
            if (id != null && id > 0) {
                result.add(id);
            }
            if (result.size() >= 20) {
                break;
            }
        }
        return List.copyOf(result);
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
                    || !Objects.equals(row.getKnowledgeType(), candidate.knowledgeType())) {
                warnings.add("流程候选未通过 MySQL 状态核实：" + candidate.id());
                invalid.add(candidate.id());
                continue;
            }
            if (!Objects.equals(row.getVersion(), candidate.version())) {
                // 版本漂移不是失效：使用 MySQL 当前启用版本，避免误清省略记录或漏掉更新。
                warnings.add("流程候选版本已更新，使用 MySQL 权威版本：" + candidate.id());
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
