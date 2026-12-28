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
 * 该对象通过 RunnableConfig metadata 传递，控制本轮渲染预算、优先级、工具已展示块和降级状态。</p>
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
    private volatile int availableTokens = -1;
    private volatile Map<Long, DomainKnowledgeBlock> blocks;
    private volatile DomainKnowledgeRenderer.Rendered rendered;
    private final Map<Long, Long> upgradedChildToParent = new LinkedHashMap<>();

    public DomainKnowledgeRuntime(String agentType, Map<Long, DomainKnowledgeBlock> blocks, int maxTokens,
                                  int overflowTokens, List<String> notices, boolean stateReplace,
                                  Set<Long> addedIds, Set<Long> upgradedIds, Set<Long> rehitIds) {
        this.agentType = normalizeAgent(agentType);
        this.blocks = copyBlocks(blocks);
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
        return new DomainKnowledgeRuntime(agentType, Map.of(), 512, 0, notices, false, Set.of(), Set.of(), Set.of());
    }

    public String agentType() {
        return agentType;
    }

    public Map<Long, DomainKnowledgeBlock> blocks() {
        return blocks;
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

    /** 工具路径把新的已核实 Map 合并回运行时并失效渲染缓存。 */
    public synchronized void replaceBlocks(Map<Long, DomainKnowledgeBlock> updated) {
        this.blocks = copyBlocks(updated);
        this.rendered = null;
    }

    /** 记录当前模型请求已通过工具正文展示的块，系统提示不重复注入。 */
    public synchronized void markToolShown(List<Long> ids) {
        if (ids != null) {
            toolShownIds.addAll(ids);
            this.rendered = null;
        }
    }

    public synchronized void recordUpgradeMapping(Map<Long, Long> childToParent) {
        if (childToParent != null) {
            upgradedChildToParent.putAll(childToParent);
        }
    }

    public Long mapUpgradedParent(Long requestedId) {
        return upgradedChildToParent.get(requestedId);
    }

    public synchronized void invalidateRendered() {
        this.rendered = null;
    }

    /** 按当前块优先级过滤已工具展示的块后渲染并缓存。 */
    public DomainKnowledgeRenderer.Rendered rendered() {
        DomainKnowledgeRenderer.Rendered value = rendered;
        if (value == null) {
            synchronized (this) {
                value = rendered;
                if (value == null) {
                    List<DomainKnowledgeBlock> visible = new ArrayList<>();
                    for (DomainKnowledgeBlock block : blocks.values()) {
                        if (!toolShownIds.contains(block.id())) {
                            visible.add(block);
                        }
                    }
                    boolean noticeStillVisible = !visible.isEmpty() || notices.isEmpty()
                            || blocks.isEmpty() || blocks.keySet().stream()
                            .anyMatch(id -> !toolShownIds.contains(id));
                    value = DomainKnowledgeRenderer.render(visible, maxTokens, overflowTokens, availableTokens,
                            noticeStillVisible ? notices : List.of());
                    rendered = value;
                }
            }
        }
        return value;
    }

    public DomainKnowledgeRuntime forAgent(String targetAgentType) {
        DomainKnowledgeRuntime copy = new DomainKnowledgeRuntime(targetAgentType, blocks, maxTokens,
                overflowTokens, notices, stateReplace, addedIds, upgradedIds, rehitIds);
        copy.availableTokens = availableTokens;
        copy.toolShownIds.addAll(toolShownIds);
        copy.upgradedChildToParent.putAll(upgradedChildToParent);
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
