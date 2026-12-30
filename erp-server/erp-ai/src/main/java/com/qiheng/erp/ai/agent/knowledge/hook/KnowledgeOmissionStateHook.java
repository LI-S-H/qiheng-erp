package com.qiheng.erp.ai.agent.knowledge.hook;

import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.hook.AgentHook;
import com.alibaba.cloud.ai.graph.agent.hook.HookPosition;
import com.alibaba.cloud.ai.graph.agent.hook.HookPositions;
import com.qiheng.erp.ai.agent.knowledge.context.KnowledgeOmissionState;

import java.util.Map;
import java.util.concurrent.CompletableFuture;

/**
 * 在智能体开始前把本轮懒更新后的省略记录写入 State 的 omittedKnowledgeRefs 键。
 *
 * <p>只持久化知识类型→ID→最后已提示版本，不写正文，也不因复核失败清空历史记录。</p>
 */
@HookPositions({HookPosition.BEFORE_AGENT})
public final class KnowledgeOmissionStateHook extends AgentHook {

    @Override
    public CompletableFuture<Map<String, Object>> beforeAgent(OverAllState state, RunnableConfig config) {
        Object raw = config == null ? null : config.metadata(KnowledgeOmissionState.METADATA_KEY).orElse(null);
        if (!(raw instanceof KnowledgeOmissionState omission)) {
            return CompletableFuture.completedFuture(Map.of());
        }
        Object next = omission.asStateMap();
        Object existing = state == null ? null : state.data().get(KnowledgeOmissionState.STATE_KEY);
        // 先按 KnowledgeOmissionState 读取归一化（兼容真实 Redis/JSON 反序列化后的字符串内层键），
        // 复核失败/降级或未产生新提示时与 Checkpoint 一致就不再写状态，避免推进 Checkpoint 版本。
        if (KnowledgeOmissionState.read(existing).asStateMap().equals(next)) {
            return CompletableFuture.completedFuture(Map.of());
        }
        return CompletableFuture.completedFuture(Map.of(KnowledgeOmissionState.STATE_KEY, next));
    }

    @Override
    public Map<String, KeyStrategy> getKeyStrategys() {
        return Map.of(KnowledgeOmissionState.STATE_KEY, KeyStrategy.REPLACE);
    }

    @Override
    public int getOrder() {
        return 125;
    }

    @Override
    public String getName() {
        return "knowledge_omission_state";
    }
}
