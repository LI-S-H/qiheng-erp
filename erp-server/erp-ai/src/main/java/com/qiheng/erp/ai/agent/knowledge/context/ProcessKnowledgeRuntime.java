package com.qiheng.erp.ai.agent.knowledge.context;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.qiheng.erp.ai.agent.knowledge.renderer.ProcessKnowledgeRenderer;
import com.qiheng.erp.ai.capability.knowledge.common.model.KnowledgeOmissionHint;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessTurnResult;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 服务端可信的操作流程知识运行上下文。
 *
 * <p>不进入 State 持久化；State 仅保存 {@code processContext} 完整知识 Map。该对象通过运行配置
 * metadata 传递给渲染器、工具与门禁，控制渲染预算、工具已展示知识和压缩后清空行为；
 * 仅主智能体注册渲染与工具，分析/SQL/报告不接收该运行上下文。</p>
 */
public final class ProcessKnowledgeRuntime {

    public static final String METADATA_KEY = "processKnowledgeContext";
    public static final String STATE_KEY = "processContext";
    public static final String AGENT_MAIN = "MAIN";

    private final String agentType;
    private final int maxTokens;
    private final int overflowTokens;
    private final List<String> notices;
    private final boolean stateReplace;
    private final Set<Long> addedIds;
    private final Set<Long> rehitIds;
    private final List<KnowledgeOmissionHint> promptOmitted;
    private final Map<Long, ProcessKnowledge> knowledge;
    private final Map<Long, Integer> toolShownVersions = new LinkedHashMap<>();
    private volatile int availableTokens = -1;
    private volatile ProcessKnowledgeRenderer.Rendered rendered;

    public ProcessKnowledgeRuntime(String agentType, Map<Long, ProcessKnowledge> knowledge, int maxTokens,
                                   int overflowTokens, List<String> notices, boolean stateReplace,
                                   Set<Long> addedIds, Set<Long> rehitIds,
                                   List<KnowledgeOmissionHint> promptOmitted) {
        this.agentType = normalizeAgent(agentType);
        this.knowledge = copyKnowledge(knowledge);
        this.maxTokens = Math.max(1, maxTokens);
        this.overflowTokens = Math.max(0, overflowTokens);
        this.notices = notices == null ? List.of() : List.copyOf(notices);
        this.stateReplace = stateReplace;
        this.addedIds = addedIds == null ? Set.of() : Set.copyOf(addedIds);
        this.rehitIds = rehitIds == null ? Set.of() : Set.copyOf(rehitIds);
        this.promptOmitted = promptOmitted == null ? List.of() : List.copyOf(promptOmitted);
    }

    public ProcessKnowledgeRuntime(String agentType, Map<Long, ProcessKnowledge> knowledge, int maxTokens) {
        this(agentType, knowledge, maxTokens, 0, List.of(), true, Set.of(), Set.of(), List.of());
    }

    /** 由流程业务层准备结果构建主智能体视图；运行时对象不进入业务层。 */
    public static ProcessKnowledgeRuntime from(ProcessTurnResult result) {
        if (result == null) {
            return null;
        }
        Set<Long> rehit = Set.of();
        if (result.trace() != null && result.trace().retrieval() != null) {
            rehit = new LinkedHashSet<>(result.trace().retrieval().rehitIds());
        }
        return new ProcessKnowledgeRuntime(AGENT_MAIN, result.processContext(), result.maxTokens(),
                result.overflowTokens(), result.notices(), result.stateReplace(), result.addedIds(), rehit,
                List.of());
    }

    public static ProcessKnowledgeRuntime empty(String agentType) {
        return new ProcessKnowledgeRuntime(agentType, Map.of(), 1, 0, List.of(), true, Set.of(), Set.of(),
                List.of());
    }

    /** 复核/准备不可用时禁止替换已有检查点，本轮仅渲染降级提示。 */
    public static ProcessKnowledgeRuntime unavailable(String agentType, List<String> notices) {
        return new ProcessKnowledgeRuntime(agentType, Map.of(), 512, 0, notices, false, Set.of(), Set.of(),
                List.of());
    }

    public ProcessKnowledgeRuntime withPromptOmitted(List<KnowledgeOmissionHint> hints) {
        ProcessKnowledgeRuntime copy = new ProcessKnowledgeRuntime(agentType, knowledge, maxTokens, overflowTokens,
                notices, stateReplace, addedIds, rehitIds, hints);
        copy.availableTokens = availableTokens;
        copy.toolShownVersions.putAll(toolShownVersions);
        return copy;
    }

    public String agentType() {
        return agentType;
    }

    public boolean isMainAgent() {
        return AGENT_MAIN.equals(agentType);
    }

    public Map<Long, ProcessKnowledge> knowledge() {
        return knowledge;
    }

    /** 写回 State 的权威 Map 引用。 */
    public Map<Long, ProcessKnowledge> contextMap() {
        return knowledge;
    }

    public int maxTokens() {
        return maxTokens;
    }

    public int overflowTokens() {
        return overflowTokens;
    }

    public List<String> notices() {
        return notices;
    }

    public boolean stateReplace() {
        return stateReplace;
    }

    public Set<Long> addedIds() {
        return addedIds;
    }

    public Set<Long> rehitIds() {
        return rehitIds;
    }

    public List<KnowledgeOmissionHint> promptOmitted() {
        return promptOmitted;
    }

    public int availableTokens() {
        return availableTokens;
    }

    public void setAvailableTokens(int availableTokens) {
        this.availableTokens = availableTokens;
        this.rendered = null;
    }

    public synchronized Map<Long, Integer> toolShownVersions() {
        return Map.copyOf(toolShownVersions);
    }

    public synchronized Set<Long> toolShownIds() {
        return Set.copyOf(toolShownVersions.keySet());
    }

    /** 当前智能体实际可见正文的 ID→版本（System 已展示 + 工具已展示）。 */
    public synchronized Map<Long, Integer> visibleVersions() {
        Map<Long, Integer> visible = new LinkedHashMap<>();
        for (Long id : rendered().includedIds()) {
            ProcessKnowledge item = knowledge.get(id);
            if (item != null) {
                visible.put(id, item.version());
            }
        }
        for (Map.Entry<Long, Integer> entry : toolShownVersions.entrySet()) {
            ProcessKnowledge item = knowledge.get(entry.getKey());
            visible.putIfAbsent(entry.getKey(), item == null ? entry.getValue() : item.version());
        }
        return Collections.unmodifiableMap(visible);
    }

    public synchronized Set<Long> visibleIds() {
        return Set.copyOf(visibleVersions().keySet());
    }

    /** 记录本调用方通过工具正文看到的版本；System 已展示同版本不重复注入。 */
    public synchronized void markToolShown(Map<Long, Integer> versions) {
        if (versions == null || versions.isEmpty()) {
            return;
        }
        for (Map.Entry<Long, Integer> entry : versions.entrySet()) {
            if (entry.getKey() == null || entry.getValue() == null) {
                continue;
            }
            toolShownVersions.put(entry.getKey(), entry.getValue());
            this.rendered = null;
        }
    }

    /** 工具消息被历史压缩后正文可能不再可见，允许重新检索取回。 */
    public synchronized void clearToolShown() {
        if (!toolShownVersions.isEmpty()) {
            toolShownVersions.clear();
            this.rendered = null;
        }
    }

    public synchronized void invalidateRendered() {
        this.rendered = null;
    }

    public synchronized ProcessKnowledgeRenderer.Rendered rendered() {
        if (rendered == null) {
            List<ProcessKnowledge> ordered = new ArrayList<>(knowledge.values());
            rendered = ProcessKnowledgeRenderer.render(ordered, maxTokens, overflowTokens, availableTokens,
                    notices, promptOmitted);
        }
        return rendered;
    }

    public static ProcessKnowledgeRuntime fromConfig(RunnableConfig config) {
        if (config == null) {
            return null;
        }
        Object value = config.metadata(METADATA_KEY).orElse(null);
        return value instanceof ProcessKnowledgeRuntime runtime ? runtime : null;
    }

    public static int tokensFromConfig(RunnableConfig config) {
        ProcessKnowledgeRuntime runtime = fromConfig(config);
        return runtime == null ? 0 : runtime.rendered().tokens();
    }

    private static Map<Long, ProcessKnowledge> copyKnowledge(Map<Long, ProcessKnowledge> source) {
        Map<Long, ProcessKnowledge> ordered = new LinkedHashMap<>();
        if (source != null) {
            for (Map.Entry<Long, ProcessKnowledge> entry : source.entrySet()) {
                if (entry.getKey() != null && entry.getValue() != null) {
                    ordered.put(entry.getKey(), entry.getValue());
                }
            }
        }
        return Collections.unmodifiableMap(ordered);
    }

    private static String normalizeAgent(String agentType) {
        return agentType == null || agentType.isBlank() ? AGENT_MAIN : agentType.trim().toUpperCase();
    }
}
