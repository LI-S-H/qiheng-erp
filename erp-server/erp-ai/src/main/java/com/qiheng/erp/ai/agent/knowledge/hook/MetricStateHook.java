package com.qiheng.erp.ai.agent.knowledge.hook;

import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.hook.AgentHook;
import com.alibaba.cloud.ai.graph.agent.hook.HookPosition;
import com.alibaba.cloud.ai.graph.agent.hook.HookPositions;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 在智能体开始前把服务端可信指标 Map 写入 State 的 metricContext 键。
 *
 * <p>不把 Long 键 Map 放进初始 input，避免框架 deepCopyMap 把 Map key 强转 String；
 * 由 BEFORE_AGENT Hook 返回状态更新，RedisSaver 仍按 {@code Map<Long, MetricDefinition>}
 * 语义持久化并在恢复时兼容读取。</p>
 */
@HookPositions({HookPosition.BEFORE_AGENT})
public final class MetricStateHook extends AgentHook {

    @Override
    public CompletableFuture<Map<String, Object>> beforeAgent(OverAllState state, RunnableConfig config) {
        MetricKnowledgeRuntime runtime = MetricKnowledgeRuntime.fromConfig(config);
        if (runtime == null || !runtime.stateReplace()) {
            // 历史复核失败或准备超时时保留原检查点，等待下一轮重新核验，避免永久清空。
            return CompletableFuture.completedFuture(Map.of());
        }
        Map<Long, MetricDefinition> definitions = runtime.definitions();
        return CompletableFuture.completedFuture(Map.of(MetricKnowledgeRuntime.STATE_KEY, definitions));
    }

    @Override
    public Map<String, KeyStrategy> getKeyStrategys() {
        return Map.of(MetricKnowledgeRuntime.STATE_KEY, KeyStrategy.REPLACE);
    }

    @Override
    public int getOrder() {
        return 110;
    }

    @Override
    public String getName() {
        return "metric_state";
    }
}
