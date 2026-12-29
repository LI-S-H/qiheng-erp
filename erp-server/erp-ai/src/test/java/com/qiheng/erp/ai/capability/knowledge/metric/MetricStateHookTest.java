package com.qiheng.erp.ai.capability.knowledge.metric;



import com.qiheng.erp.ai.agent.knowledge.hook.MetricStateHook;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.alibaba.cloud.ai.graph.KeyStrategy;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import org.junit.jupiter.api.Test;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MetricStateHookTest {

    @Test
    @SuppressWarnings("unchecked")
    void writesDefinitionsIntoStateOnlyWhenTrustedRuntimePresent() {
        MetricStateHook hook = new MetricStateHook();
        MetricDefinition definition = new MetricDefinition(1005L, "库存金额", "定义", "公式",
                java.util.List.of(), java.util.List.of(), "元", "warehouse", 1, 1);
        MetricKnowledgeRuntime runtime = new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_MAIN,
                Map.of(1005L, definition), java.util.Set.of(), 12000);
        RunnableConfig config = RunnableConfig.builder().threadId("state-hook")
                .addMetadata(MetricKnowledgeRuntime.METADATA_KEY, runtime).build();

        Map<String, Object> update = hook.beforeAgent(new OverAllState(), config).join();

        assertThat(update).containsKey(MetricKnowledgeRuntime.STATE_KEY);
        Map<Long, MetricDefinition> definitions =
                (Map<Long, MetricDefinition>) update.get(MetricKnowledgeRuntime.STATE_KEY);
        assertThat(definitions).containsOnlyKeys(1005L);
        assertThat(definitions.get(1005L).name()).isEqualTo("库存金额");
        assertThat(hook.beforeAgent(new OverAllState(),
                RunnableConfig.builder().threadId("no-runtime").build()).join()).isEmpty();
        assertThat(hook.beforeAgent(new OverAllState(), null).join()).isEmpty();
        assertThat(hook.getKeyStrategys())
                .containsEntry(MetricKnowledgeRuntime.STATE_KEY, KeyStrategy.REPLACE);
        assertThat(hook.getOrder()).isEqualTo(110);
        assertThat(hook.getName()).isEqualTo("metric_state");
    }

    @Test
    void skipsStateReplacementWhenHistoryVerificationFailedOrTimedOut() {
        MetricStateHook hook = new MetricStateHook();
        MetricKnowledgeRuntime unavailable = MetricKnowledgeRuntime.unavailable(
                MetricKnowledgeRuntime.AGENT_MAIN, java.util.List.of("暂时无法核实"));
        RunnableConfig config = RunnableConfig.builder().threadId("state-hook-unavailable")
                .addMetadata(MetricKnowledgeRuntime.METADATA_KEY, unavailable).build();

        assertThat(hook.beforeAgent(new OverAllState(), config).join()).isEmpty();
        assertThat(unavailable.stateReplace()).isFalse();
    }
}
