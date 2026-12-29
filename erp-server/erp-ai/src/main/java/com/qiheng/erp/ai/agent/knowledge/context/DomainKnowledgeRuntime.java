package com.qiheng.erp.ai.agent.knowledge.context;

import com.qiheng.erp.ai.agent.knowledge.renderer.DomainKnowledgeRenderer;
import com.qiheng.erp.ai.capability.knowledge.common.model.KnowledgeOmissionHint;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainBlockReference;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeBlock;
import com.alibaba.cloud.ai.graph.RunnableConfig;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 服务端可信的领域知识运行上下文。
 *
 * <p>不进入 State 持久化；State 只保存单层 Map&lt;Long, DomainKnowledgeBlock&gt;。
 * 该对象通过 RunnableConfig metadata 传递，控制本轮渲染预算、优先级、工具已展示块和降级状态。
 * 主智能体与分析子运行时通过 forAgent 共享前置增强快照，工具可见性和补读资格仅在各自运行时有效。</p>
 */
public final class DomainKnowledgeRuntime {

    public static final String METADATA_KEY = "domainKnowledgeContext";
    public static final String STATE_KEY = "domainKnowledge";
    public static final String AGENT_MAIN = "MAIN";
    public static final String AGENT_ANALYSIS = "ANALYSIS";

    private final String agentType;
    private final int maxTokens;
    private final int overflowTokens;
    private final List<String> notices;
    private final boolean stateReplace;
    private final Set<Long> addedIds;
    private final Set<Long> upgradedIds;
    private final Set<Long> rehitIds;
    private final Set<Long> toolShownIds = new LinkedHashSet<>();
    private final List<KnowledgeOmissionHint> promptOmitted;
    private final SharedState shared;
    private volatile int availableTokens = -1;
    private volatile DomainKnowledgeRenderer.Rendered rendered;
    private final Map<Long, DomainBlockReference> toolReferences = new LinkedHashMap<>();

    /** 仅保存工具结果或补读提示身份，补读时从数据库获取正文并重新验证版本。 */

    private static final class SharedState {
        private final Map<Long, DomainKnowledgeBlock> blocks;
        private final Map<Long, Long> upgradedChildToParent = new LinkedHashMap<>();

        private SharedState(Map<Long, DomainKnowledgeBlock> blocks) {
            this.blocks = copyBlocks(blocks);
        }
    }

    public DomainKnowledgeRuntime(String agentType, Map<Long, DomainKnowledgeBlock> blocks, int maxTokens,
                                  int overflowTokens, List<String> notices, boolean stateReplace,
                                  Set<Long> addedIds, Set<Long> upgradedIds, Set<Long> rehitIds) {
        this(agentType, maxTokens, overflowTokens, notices, stateReplace, addedIds, upgradedIds, rehitIds,
                new SharedState(blocks), List.of());
    }

    private DomainKnowledgeRuntime(String agentType, int maxTokens,
                                   int overflowTokens, List<String> notices, boolean stateReplace,
                                   Set<Long> addedIds, Set<Long> upgradedIds, Set<Long> rehitIds,
                                   SharedState shared, List<KnowledgeOmissionHint> promptOmitted) {
        this.agentType = normalizeAgent(agentType);
        this.shared = shared;
        this.maxTokens = Math.max(1, maxTokens);
        this.overflowTokens = Math.max(0, overflowTokens);
        this.notices = notices == null ? List.of() : List.copyOf(notices);
        this.stateReplace = stateReplace;
        this.addedIds = addedIds == null ? Set.of() : Set.copyOf(addedIds);
        this.upgradedIds = upgradedIds == null ? Set.of() : Set.copyOf(upgradedIds);
        this.rehitIds = rehitIds == null ? Set.of() : Set.copyOf(rehitIds);
        this.promptOmitted = promptOmitted == null ? List.of() : List.copyOf(promptOmitted);
    }

    /** 携带因预算未入 Map 的领域补读提示，提示只含 ID/标题，不携带正文。 */
    public DomainKnowledgeRuntime withPromptOmitted(List<KnowledgeOmissionHint> hints) {
        DomainKnowledgeRuntime copy = new DomainKnowledgeRuntime(agentType, maxTokens, overflowTokens, notices,
                stateReplace, addedIds, upgradedIds, rehitIds, shared, hints);
        copy.availableTokens = availableTokens;
        return copy;
    }

    public DomainKnowledgeRuntime(String agentType, Map<Long, DomainKnowledgeBlock> blocks, int maxTokens) {
        this(agentType, blocks, maxTokens, 0, List.of(), true, Set.of(), Set.of(), Set.of());
    }

    /** 由领域业务层准备结果构建主智能体视图；运行时对象不进入业务层。 */
    public static DomainKnowledgeRuntime from(com.qiheng.erp.ai.capability.knowledge.domain.DomainTurnResult result) {
        if (result == null) {
            return null;
        }
        DomainKnowledgeRuntime runtime = new DomainKnowledgeRuntime(AGENT_MAIN, result.domainContext(),
                result.maxTokens(), result.overflowTokens(), result.notices(), result.stateReplace(),
                result.addedIds(), result.upgradedIds(), result.rehitIds());
        runtime.recordUpgradeMapping(result.upgradedChildToParent());
        return runtime;
    }

    public static DomainKnowledgeRuntime empty(String agentType) {
        return new DomainKnowledgeRuntime(agentType, Map.of(), 1, 0, List.of(), true, Set.of(), Set.of(), Set.of());
    }

    /** 复核/准备不可用时禁止替换已有检查点，本轮渲染降级提示。 */
    public static DomainKnowledgeRuntime unavailable(String agentType, List<String> notices) {
        return new DomainKnowledgeRuntime(agentType, Map.of(), 512, 0, notices, false, Set.of(), Set.of(),
                Set.of());
    }

    public String agentType() {
        return agentType;
    }

    public Map<Long, DomainKnowledgeBlock> blocks() {
        return shared.blocks;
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

    public Set<Long> upgradedIds() {
        return upgradedIds;
    }

    public Set<Long> rehitIds() {
        return rehitIds;
    }

    public synchronized Set<Long> toolShownIds() {
        return Set.copyOf(toolShownIds);
    }

    public int availableTokens() {
        return availableTokens;
    }

    public void setAvailableTokens(int availableTokens) {
        this.availableTokens = availableTokens;
        this.rendered = null;
    }

    /** 仅用本智能体可见的块去重，预算省略块仍可检索。 */
    public synchronized Set<Long> visibleIds() {
        Set<Long> visible = new LinkedHashSet<>(rendered().includedIds());
        visible.addAll(toolShownIds);
        return Set.copyOf(visible);
    }

    /** 当前智能体实际可见的知识正文引用（ID→文档/版本/Hash），用于工具按版本去重。 */
    public synchronized Map<Long, DomainBlockReference> visibleReferences() {
        Map<Long, DomainBlockReference> visible = new LinkedHashMap<>();
        for (Long id : rendered().includedIds()) {
            DomainKnowledgeBlock block = shared.blocks.get(id);
            if (block != null) {
                visible.put(id, new DomainBlockReference(block.documentId(), block.documentVersion(),
                        block.contentHash()));
            }
        }
        for (Long id : toolShownIds) {
            DomainBlockReference reference = toolReferences.get(id);
            DomainKnowledgeBlock block = shared.blocks.get(id);
            if (reference != null) {
                visible.putIfAbsent(id, reference);
            } else if (block != null) {
                visible.putIfAbsent(id, new DomainBlockReference(block.documentId(), block.documentVersion(),
                        block.contentHash()));
            }
        }
        return Collections.unmodifiableMap(visible);
    }

    public synchronized void rememberToolResults(List<DomainKnowledgeBlock> blocks) {
        for (var block : blocks) {
            toolReferences.put(block.id(), new DomainBlockReference(block.documentId(), block.documentVersion(),
                    block.contentHash()));
        }
    }

    public synchronized DomainBlockReference toolReference(Long id) {
        return toolReferences.get(id);
    }

    /** 当前智能体可信工具/提示引用快照，供领域补读复核。 */
    public synchronized Map<Long, DomainBlockReference> references() {
        return Map.copyOf(toolReferences);
    }

    /** 当前智能体累计的子块到完整父块映射。 */
    public Map<Long, Long> upgradedMappings() {
        synchronized (shared) {
            return Map.copyOf(shared.upgradedChildToParent);
        }
    }

    /** 记录当前模型请求已通过工具正文展示的块，系统提示不重复注入。 */
    public synchronized void markToolShown(List<Long> ids) {
        if (ids != null && !ids.isEmpty()) {
            toolShownIds.addAll(ids);
            this.rendered = null;
        }
    }

    /** 工具消息被历史压缩后，已通过工具展示的正文可能不再可见，允许再次检索。 */
    public synchronized void clearToolShown() {
        if (!toolShownIds.isEmpty()) {
            toolShownIds.clear();
            this.rendered = null;
        }
    }

    public synchronized List<KnowledgeOmissionHint> promptOmitted() {
        return promptOmitted;
    }

    public synchronized void recordUpgradeMapping(Map<Long, Long> childToParent) {
        if (childToParent != null && !childToParent.isEmpty()) {
            synchronized (shared) {
                shared.upgradedChildToParent.putAll(childToParent);
            }
        }
    }

    public Long mapUpgradedParent(Long requestedId) {
        synchronized (shared) {
            return shared.upgradedChildToParent.get(requestedId);
        }
    }

    public synchronized void invalidateRendered() {
        this.rendered = null;
    }

    /** 各智能体独立渲染前置快照，工具正文只出现在调用方消息内。 */
    public synchronized DomainKnowledgeRenderer.Rendered rendered() {
        if (rendered == null) {
            List<DomainKnowledgeBlock> visible = shared.blocks.values().stream()
                    .filter(block -> !toolShownIds.contains(block.id())).toList();
            rendered = DomainKnowledgeRenderer.render(visible, maxTokens, overflowTokens, availableTokens, notices,
                    promptOmitted);
        }
        return rendered;
    }

    public DomainKnowledgeRuntime forAgent(String targetAgentType) {
        DomainKnowledgeRuntime copy = new DomainKnowledgeRuntime(targetAgentType, maxTokens,
                overflowTokens, notices, stateReplace, addedIds, upgradedIds, rehitIds, shared, promptOmitted);
        copy.availableTokens = availableTokens;
        return copy;
    }

    public static DomainKnowledgeRuntime fromConfig(RunnableConfig config) {
        if (config == null) {
            return null;
        }
        Object value = config.metadata(METADATA_KEY).orElse(null);
        return value instanceof DomainKnowledgeRuntime runtime ? runtime : null;
    }

    public static int tokensFromConfig(RunnableConfig config) {
        DomainKnowledgeRuntime runtime = fromConfig(config);
        return runtime == null ? 0 : runtime.rendered().tokens();
    }

    private static Map<Long, DomainKnowledgeBlock> copyBlocks(Map<Long, DomainKnowledgeBlock> source) {
        Map<Long, DomainKnowledgeBlock> ordered = new LinkedHashMap<>();
        if (source != null) {
            for (Map.Entry<Long, DomainKnowledgeBlock> entry : source.entrySet()) {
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
