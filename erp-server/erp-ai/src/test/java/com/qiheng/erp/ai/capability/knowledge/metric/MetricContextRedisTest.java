package com.qiheng.erp.ai.capability.knowledge.metric;





import com.qiheng.erp.ai.agent.knowledge.hook.MetricStateHook;
import com.qiheng.erp.ai.agent.knowledge.interceptor.MetricKnowledgeInterceptor;
import com.qiheng.erp.ai.agent.knowledge.renderer.MetricKnowledgeRenderer;
import com.qiheng.erp.ai.agent.knowledge.context.MetricKnowledgeRuntime;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisSaver;
import com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.SpringAIJacksonStateSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.runtime.context.ContextCompressionHook;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDependency;
import com.qiheng.erp.ai.infrastructure.config.properties.AiContextProperties;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.redisson.Redisson;
import org.redisson.config.Config;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 真实 RedisSaver 验证指标 State 序列化、知识注入、压缩保留和会话恢复。 */
@EnabledIfEnvironmentVariable(named = "ERP_METRIC_REDIS_TEST", matches = "true")
class MetricContextRedisTest {

    private static final String SUMMARY = "## 目标\n查库存\n## 工作状态\n进行中\n## 下一步\n继续";

    @Test
    void metricContextSurvivesRedisCheckpointCompressionAndInjection() throws Exception {
        Config config = new Config();
        config.useSingleServer().setAddress(System.getenv().getOrDefault("ERP_METRIC_REDIS_URL",
                "redis://127.0.0.1:6379"));
        var redis = Redisson.create(config);
        try {
            var saver = RedisSaver.builder().redisson(redis)
                    .stateSerializer(new SpringAIJacksonStateSerializer(OverAllState::new)).build();
            AtomicReference<Prompt> captured = new AtomicReference<>();
            ChatModel model = mock(ChatModel.class);
            when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
                captured.set(invocation.getArgument(0));
                return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("已按口径回答")))));
            });
            ChatModel summaryModel = mock(ChatModel.class);
            AtomicReference<Prompt> summaryPrompt = new AtomicReference<>();
            when(summaryModel.call(any(Prompt.class))).thenAnswer(invocation -> {
                summaryPrompt.set(invocation.getArgument(0));
                return new ChatResponse(List.of(new Generation(new AssistantMessage(SUMMARY))));
            });
            var contextProperties = new AiContextProperties(true, 200, 50, 2, false,
                    "flash", 60, 4000, 10000, 1000, 2000);
            var compression = new ContextCompressionHook(summaryModel, contextProperties, "输出结构摘要", null);
            var agent = ReactAgent.builder().name("metric-context-redis-test").model(model)
                    .systemPrompt("基础提示")
                    .hooks(new MetricStateHook(), compression)
                    .interceptors(new MetricKnowledgeInterceptor("MAIN"))
                    .saver(saver).releaseThread(false).build();
            String threadId = "metric-context:" + UUID.randomUUID();
            var configOuter = RunnableConfig.builder().threadId(threadId).build();
            Map<Long, MetricDefinition> initial = new HashMap<>();
            initial.put(1005L, new MetricDefinition(1005L, "库存金额", "库存资金占用金额", "库存数量 × 参考采购价",
                    List.of(new MetricDependency("库存与价格", List.of("warehouse_stock", "product"),
                            "stock_qty × reference_purchase_price / 10000")),
                    List.of("参考价为空标未知"), "元", "warehouse", 1, 1));
            MetricKnowledgeRuntime runtime = new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_MAIN,
                    initial, null, 12000);
            var runConfig = RunnableConfig.builder(configOuter)
                    .addMetadata(MetricKnowledgeRuntime.METADATA_KEY, runtime).build();
            agent.stream("库存金额怎么算", runConfig).collectList().block(Duration.ofSeconds(20));

            // 模型实际收到的系统消息包含指标知识，消息历史里不额外追加知识消息
            Prompt firstPrompt = captured.get();
            assertThat(firstPrompt).isNotNull();
            String systemText = firstPrompt.getSystemMessage() == null ? "" : firstPrompt.getSystemMessage().getText();
            assertThat(systemText).contains("基础提示", MetricKnowledgeRenderer.MARKER, "库存金额", "参考价为空标未知");
            assertThat(firstPrompt.getInstructions().stream().filter(UserMessage.class::isInstance)
                    .map(Message::getText)).noneMatch(text -> text != null && text.contains(MetricKnowledgeRenderer.MARKER));

            var checkpoint = saver.get(configOuter).orElseThrow();
            Map<Long, MetricDefinition> restored = MetricContextState.read(
                    checkpoint.getState().get(MetricKnowledgeRuntime.STATE_KEY), new ObjectMapper());
            assertThat(restored).containsOnlyKeys(1005L);
            assertThat(restored.get(1005L).formula()).isEqualTo("库存数量 × 参考采购价");

            // 追加长历史触发上下文压缩：知识区不计入摘要转录，压缩后 Map 保留
            List<Message> longMessages = new ArrayList<>();
            longMessages.add(new UserMessage("继续分析" + "很长的内容".repeat(120)));
            for (int index = 0; index < 4; index++) {
                longMessages.add(new AssistantMessage("历史回复" + "很长的内容".repeat(120)));
                longMessages.add(new UserMessage("历史问题" + "很长的内容".repeat(120)));
            }
            agent.getAndCompileGraph().updateState(configOuter, Map.of("messages", longMessages));
            agent.stream(Map.of("messages", List.of(new UserMessage("继续"))), runConfig)
                    .collectList().block(Duration.ofSeconds(20));
            assertThat(summaryPrompt.get()).isNotNull();
            String summaryInput = summaryPrompt.get().getInstructions().stream()
                    .map(Message::getText).reduce("", (left, right) -> left + "\n" + right);
            assertThat(summaryInput).doesNotContain(MetricKnowledgeRenderer.MARKER, "库存数量 × 参考采购价");
            assertThat(summaryPrompt.get().getSystemMessage().getText()).doesNotContain(MetricKnowledgeRenderer.MARKER);
            var after = saver.get(configOuter).orElseThrow();
            assertThat(after.getState().get("messages").toString()).contains(ContextCompressionHook.SUMMARY_PREFIX);
            Map<Long, MetricDefinition> afterCompression = MetricContextState.read(
                    after.getState().get(MetricKnowledgeRuntime.STATE_KEY), new ObjectMapper());
            assertThat(afterCompression).containsOnlyKeys(1005L);
            // 压缩后的模型请求仍重新注入完整指标知识区
            assertThat(captured.get().getSystemMessage().getText()).contains("库存金额", "库存数量 × 参考采购价");

            // 新建 RedisSaver 模拟重启后恢复会话状态
            var restartedSaver = RedisSaver.builder().redisson(redis)
                    .stateSerializer(new SpringAIJacksonStateSerializer(OverAllState::new)).build();
            var recovered = restartedSaver.get(configOuter).orElseThrow();
            Map<Long, MetricDefinition> recoveredMap = MetricContextState.read(
                    recovered.getState().get(MetricKnowledgeRuntime.STATE_KEY), new ObjectMapper());
            assertThat(recoveredMap).containsOnlyKeys(1005L);
            assertThat(recoveredMap.get(1005L).name()).isEqualTo("库存金额");
            // 另一个会话线程不能读取当前会话的指标检查点。
            assertThat(saver.get(RunnableConfig.builder()
                    .threadId("metric-context-other:" + UUID.randomUUID()).build())).isEmpty();
        } finally {
            redis.shutdown();
        }
    }

    @Test
    void twoSessionsKeepMetricKnowledgeIsolated() throws Exception {
        Config config = new Config();
        config.useSingleServer().setAddress(System.getenv().getOrDefault("ERP_METRIC_REDIS_URL",
                "redis://127.0.0.1:6379"));
        var redis = Redisson.create(config);
        try {
            var saver = RedisSaver.builder().redisson(redis)
                    .stateSerializer(new SpringAIJacksonStateSerializer(OverAllState::new)).build();
            AtomicReference<Prompt> captured = new AtomicReference<>();
            ChatModel model = mock(ChatModel.class);
            when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
                captured.set(invocation.getArgument(0));
                return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("ok")))));
            });
            var agent = ReactAgent.builder().name("metric-context-isolation-test").model(model)
                    .systemPrompt("基础提示")
                    .hooks(new MetricStateHook())
                    .interceptors(new MetricKnowledgeInterceptor("MAIN"))
                    .saver(saver).releaseThread(false).build();
            MetricDefinition amount = new MetricDefinition(1005L, "库存金额", "资金占用", "公式A",
                    List.of(), List.of(), "元", "warehouse", 1, 1);
            MetricDefinition slow = new MetricDefinition(1006L, "滞销", "长期无销售", "公式B",
                    List.of(), List.of(), "状态", "warehouse", 1, 1);
            String threadA = "metric-context-a:" + UUID.randomUUID();
            String threadB = "metric-context-b:" + UUID.randomUUID();
            var cfgA = RunnableConfig.builder().threadId(threadA)
                    .addMetadata(MetricKnowledgeRuntime.METADATA_KEY,
                            new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_MAIN,
                                    Map.of(1005L, amount), Set.of(), 12000))
                    .build();
            var cfgB = RunnableConfig.builder().threadId(threadB)
                    .addMetadata(MetricKnowledgeRuntime.METADATA_KEY,
                            new MetricKnowledgeRuntime(MetricKnowledgeRuntime.AGENT_MAIN,
                                    Map.of(1006L, slow), Set.of(), 12000))
                    .build();

            agent.stream("库存金额怎么算", cfgA).collectList().block(Duration.ofSeconds(20));
            String systemA = captured.get().getSystemMessage().getText();
            assertThat(systemA).contains("库存金额", "公式A").doesNotContain("滞销", "公式B");

            agent.stream("什么算滞销", cfgB).collectList().block(Duration.ofSeconds(20));
            String systemB = captured.get().getSystemMessage().getText();
            assertThat(systemB).contains("滞销", "公式B").doesNotContain("库存金额", "公式A");

            var stateA = saver.get(RunnableConfig.builder().threadId(threadA).build()).orElseThrow();
            var stateB = saver.get(RunnableConfig.builder().threadId(threadB).build()).orElseThrow();
            assertThat(MetricContextState.read(stateA.getState().get(MetricKnowledgeRuntime.STATE_KEY),
                    new ObjectMapper())).containsOnlyKeys(1005L);
            assertThat(MetricContextState.read(stateB.getState().get(MetricKnowledgeRuntime.STATE_KEY),
                    new ObjectMapper())).containsOnlyKeys(1006L);
        } finally {
            redis.shutdown();
        }
    }
}
