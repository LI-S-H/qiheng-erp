package com.qiheng.erp.ai.capability.knowledge.metric;




import com.qiheng.erp.ai.agent.knowledge.hook.MetricStateHook;
import com.qiheng.erp.ai.agent.knowledge.interceptor.MetricKnowledgeInterceptor;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.SpringAIJacksonStateSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDependency;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 验证 metricContext 经 State 序列化、BEFORE_AGENT 写入和依赖类型恢复保持正确。 */
class StateSerializeProbeTest {

    @Test
    void metricContextSurvivesStateSerializerAndAgentRoundTrip() throws Exception {
        var serializer = new SpringAIJacksonStateSerializer(OverAllState::new);
        MetricDefinition definition = new MetricDefinition(1005L, "库存金额", "资金占用金额", "Σ 数量 × 参考价 ÷ 10000",
                List.of(new MetricDependency("库存与价格", List.of("warehouse_stock", "product"), "按商品关联")),
                List.of("参考价为空不按0计"), "元", "warehouse", 1, 2);
        Map<String, Object> state = new LinkedHashMap<>();
        state.put(MetricKnowledgeRuntime.STATE_KEY, new LinkedHashMap<>(Map.of(1005L, definition)));

        Map<String, Object> restored = serializer.dataFromBytes(serializer.dataToBytes(state));
        Map<Long, MetricDefinition> context = MetricContextState.read(
                restored.get(MetricKnowledgeRuntime.STATE_KEY), new ObjectMapper());
        assertThat(context).containsOnlyKeys(1005L);
        MetricDefinition restoredDefinition = context.get(1005L);
        assertThat(restoredDefinition.formula()).isEqualTo(definition.formula());
        assertThat(restoredDefinition.dependencies()).singleElement().isInstanceOf(MetricDependency.class);
        assertThat(restoredDefinition.dependencies().getFirst().tables())
                .containsExactly("warehouse_stock", "product");

        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> Flux.just(
                new ChatResponse(List.of(new Generation(new AssistantMessage("ok"))))));
        var agent = ReactAgent.builder().name("metric-state-test").model(model).systemPrompt("p")
                .hooks(new MetricStateHook())
                .interceptors(new MetricKnowledgeInterceptor(MetricKnowledgeRuntime.AGENT_MAIN))
                .saver(new MemorySaver()).releaseThread(false).build();
        var runtime = new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_MAIN,
                Map.of(1005L, definition), null, 12000);
        var config = RunnableConfig.builder().threadId("metric-state-" + UUID.randomUUID())
                .addMetadata(MetricKnowledgeRuntime.METADATA_KEY, runtime).build();
        agent.stream("查询库存金额", config).collectList().block(Duration.ofSeconds(10));

        Object persisted = agent.getAndCompileGraph().getState(config).state().data()
                .get(MetricKnowledgeRuntime.STATE_KEY);
        Map<Long, MetricDefinition> persistedContext = MetricContextState.read(persisted, new ObjectMapper());
        assertThat(persistedContext).containsOnlyKeys(1005L);
        assertThat(persistedContext.get(1005L).dependencies().getFirst())
                .isInstanceOf(MetricDependency.class);
    }
}
