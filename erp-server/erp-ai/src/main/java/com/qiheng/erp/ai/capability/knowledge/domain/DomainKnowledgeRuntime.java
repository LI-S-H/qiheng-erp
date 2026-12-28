package com.qiheng.erp.ai.capability.knowledge.domain;

import com.alibaba.cloud.ai.graph.RunnableConfig;

import java.util.ArrayList;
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
 * 主智能体与分析子运行时通过 forAgent 共享可变块状态，保证子图工具新增知识可显式传回主状态。</p>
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
    private final SharedState shared;
    private volatile int availableTokens = -1;
    private volatile DomainKnowledgeRenderer.Rendered rendered;
    private volatile long renderedVersion = -1;

    private static final class SharedState {
        private Map<Long, DomainKnowledgeBlock> blocks;
        private final Map<Long, Long> upgradedChildToParent = new LinkedHashMap<>();
        private long version;

        private SharedState(Map<Long, DomainKnowledgeBlock> blocks) {
            this.blocks = copyBlocks(blocks);
        }
    }

    public DomainKnowledgeRuntime(String agentType, Map<Long, DomainKnowledgeBlock> blocks, int maxTokens,
                                  int overflowTokens, List<String> notices, boolean stateReplace,
                                  Set<Long> addedIds, Set<Long> upgradedIds, Set<Long> rehitIds) {
        this(agentType, blocks, maxTokens, overflowTokens, notices, stateReplace, addedIds, upgradedIds, rehitIds,
                new SharedState(blocks));
    }

    private DomainKnowledgeRuntime(String agentType, Map<Long, DomainKnowledgeBlock> ignoredBlocks, int maxTokens,
                                   int overflowTokens, List<String> notices, boolean stateReplace,
                                   Set<Long> addedIds, Set<Long> upgradedIds, Set<Long> rehitIds,
                                   SharedState shared) {
        this.agentType = normalizeAgent(agentType);
        this.shared = shared;
        this.maxTokens = Math.max(1, maxTokens);
        this.overflowTokens = Math.max(0, overflowTokens);
        this.notices = notices == null ? List.of() : List.copyOf(notices);
        this.stateReplace = stateReplace;
        this.addedIds = addedIds == null ? Set.of() : Set.copyOf(addedIds);
        this.upgradedIds = upgradedIds == null ? Set.of() : Set.copyOf(upgradedIds);
        this.rehitIds = rehitIds == null ? Set.of() : Set.copyOf(rehitIds);
    }

    public DomainKnowledgeRuntime(String agentType, Map<Long, DomainKnowledgeBlock> blocks, int maxTokens) {
        this(agentType, blocks, maxTokens, 0, List.of(), true, Set.of(), Set.of(), Set.of());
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

    public Set<Long> toolShownIds() {
        return Set.copyOf(toolShownIds);
    }

    public int availableTokens() {
        return availableTokens;
    }

    public void setAvailableTokens(int availableTokens) {
        this.availableTokens = availableTokens;
        this.rendered = null;
    }

    /** 工具路径把新的已核实 Map 合并回共享运行时并失效所有副本渲染缓存。 */
    public synchronized void replaceBlocks(Map<Long, DomainKnowledgeBlock> updated) {
        Map<Long, DomainKnowledgeBlock> copy = copyBlocks(updated);
        synchronized (shared) {
            shared.blocks = copy;
            shared.version++;
        }
        this.rendered = null;
    }

    /** 记录当前模型请求已通过工具正文展示的块，系统提示不重复注入。 */
    public synchronized void markToolShown(List<Long> ids) {
        if (ids != null && !ids.isEmpty()) {
            toolShownIds.addAll(ids);
            this.rendered = null;
        }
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

    /** 按当前块优先级过滤已工具展示的块后渲染并缓存，共享版本变化时重建。 */
    public DomainKnowledgeRenderer.Rendered rendered() {
        long currentVersion;
        synchronized (shared) {
            currentVersion = shared.version;
        }
        DomainKnowledgeRenderer.Rendered value = rendered;
        if (value != null && renderedVersion == currentVersion) {
            return value;
        }
        synchronized (this) {
            synchronized (shared) {
                currentVersion = shared.version;
            }
            if (rendered != null && renderedVersion == currentVersion) {
                return rendered;
            }
            List<DomainKnowledgeBlock> visible = new ArrayList<>();
            for (DomainKnowledgeBlock block : shared.blocks.values()) {
                if (!toolShownIds.contains(block.id())) {
                    visible.add(block);
                }
            }
            boolean noticeStillVisible = !visible.isEmpty() || notices.isEmpty()
                    || shared.blocks.isEmpty() || shared.blocks.keySet().stream()
                    .anyMatch(id -> !toolShownIds.contains(id));
            rendered = DomainKnowledgeRenderer.render(visible, maxTokens, overflowTokens, availableTokens,
                    noticeStillVisible ? notices : List.of());
            renderedVersion = currentVersion;
            return rendered;
        }
    }

    public DomainKnowledgeRuntime forAgent(String targetAgentType) {
        DomainKnowledgeRuntime copy = new DomainKnowledgeRuntime(targetAgentType, Map.of(), maxTokens,
                overflowTokens, notices, stateReplace, addedIds, upgradedIds, rehitIds, shared);
        copy.availableTokens = availableTokens;
        copy.toolShownIds.addAll(toolShownIds);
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
