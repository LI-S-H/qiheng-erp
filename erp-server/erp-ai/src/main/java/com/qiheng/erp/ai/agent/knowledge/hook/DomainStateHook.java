package com.qiheng.erp.ai.agent.knowledge.hook;

import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.hook.AgentHook;
import com.alibaba.cloud.ai.graph.agent.hook.HookPosition;
import com.alibaba.cloud.ai.graph.agent.hook.HookPositions;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 在智能体开始前将服务端核实的领域知识 Map 写入 State 的独立 domainKnowledge 键。
 *
 * <p>复核失败或服务不可用时 stateReplace=false，保留旧检查点等待下轮复核。</p>
 */
@HookPositions({HookPosition.BEFORE_AGENT})
public final class DomainStateHook extends AgentHook {

    @Override
    public CompletableFuture<Map<String, Object>> beforeAgent(OverAllState state, RunnableConfig config) {
        DomainKnowledgeRuntime runtime = DomainKnowledgeRuntime.fromConfig(config);
        if (runtime == null || !runtime.stateReplace()) {
            return CompletableFuture.completedFuture(Map.of());
        }
        return CompletableFuture.completedFuture(Map.of(DomainKnowledgeRuntime.STATE_KEY, runtime.blocks()));
    }

    @Override
    public Map<String, KeyStrategy> getKeyStrategys() {
        return Map.of(DomainKnowledgeRuntime.STATE_KEY, KeyStrategy.REPLACE);
    }

    @Override
    public int getOrder() {
        return 115;
    }

    @Override
    public String getName() {
        return "domain_state";
    }
}
