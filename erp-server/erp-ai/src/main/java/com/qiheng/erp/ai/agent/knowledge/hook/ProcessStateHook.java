package com.qiheng.erp.ai.agent.knowledge.hook;

import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.hook.AgentHook;
import com.alibaba.cloud.ai.graph.agent.hook.HookPosition;
import com.alibaba.cloud.ai.graph.agent.hook.HookPositions;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 在智能体开始前将服务端核实的操作流程知识 Map 写入 State 的 processContext 键。
 *
 * <p>复核失败或服务不可用时 stateReplace=false，保留旧检查点等待下轮复核。</p>
 */
@HookPositions({HookPosition.BEFORE_AGENT})
public final class ProcessStateHook extends AgentHook {

    @Override
    public CompletableFuture<Map<String, Object>> beforeAgent(OverAllState state, RunnableConfig config) {
        ProcessKnowledgeRuntime runtime = ProcessKnowledgeRuntime.fromConfig(config);
        if (runtime == null || !runtime.stateReplace()) {
            return CompletableFuture.completedFuture(Map.of());
        }
        config.metadata("runId").map(String::valueOf)
                .ifPresent(runtime::cleanGuardTempExceptRunId);
        Map<String, Object> update = new java.util.LinkedHashMap<>();
        update.put(ProcessKnowledgeRuntime.STATE_KEY, runtime.stateContextMap());
        update.put(ProcessKnowledgeRuntime.GUARD_TEMP_STATE_KEY, runtime.guardTempStateMap());
        return CompletableFuture.completedFuture(update);
    }

    @Override
    public Map<String, KeyStrategy> getKeyStrategys() {
        return Map.of(ProcessKnowledgeRuntime.STATE_KEY, KeyStrategy.REPLACE,
                ProcessKnowledgeRuntime.GUARD_TEMP_STATE_KEY, KeyStrategy.REPLACE);
    }

    @Override
    public int getOrder() {
        return 120;
    }

    @Override
    public String getName() {
        return "process_state";
    }
}
