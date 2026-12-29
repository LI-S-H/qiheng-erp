package com.qiheng.erp.ai.capability.knowledge.domain;




import com.qiheng.erp.ai.agent.knowledge.hook.DomainStateHook;
import com.qiheng.erp.ai.agent.knowledge.interceptor.DomainKnowledgeInterceptor;
import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.messages.AgentCommand;
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisSaver;
import com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.SpringAIJacksonStateSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.runtime.context.ContextCompressionHook;
import com.qiheng.erp.ai.infrastructure.config.properties.AiContextProperties;
import com.qiheng.erp.ai.shared.text.TokenEstimator;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.redisson.Redisson;
import org.redisson.config.Config;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.lang.reflect.Field;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** S09 前置知识计入压缩预算、摘要不复制前置正文、工具消息参与压缩、并发与 Redis 恢复隔离。 */
@EnabledIfEnvironmentVariable(named = "ERP_DOMAIN_REDIS_TEST", matches = "true")
class DomainV2ContextRedisTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String SUMMARY = "## 目标\n分析库存\n## 工作状态\n进行中\n## 下一步\n继续";

    private DomainKnowledgeBlock block(long id, String content) {
        return new DomainKnowledgeBlock(id, 10, 3, null, "标题" + id, "文档 > 标题" + id, content,
                com.qiheng.erp.search.domain.KnowledgeTextUtils.sha256(content), 10, 1, true);
    }

    private org.redisson.api.RedissonClient redis() {
        Config config = new Config();
        config.useSingleServer().setAddress(System.getenv().getOrDefault("ERP_DOMAIN_REDIS_URL",
                "redis://127.0.0.1:6379"));
        return Redisson.create(config);
    }

    private RedisSaver saver(org.redisson.api.RedissonClient redis) {
        return RedisSaver.builder().redisson(redis)
                .stateSerializer(new SpringAIJacksonStateSerializer(OverAllState::new)).build();
    }

    private List<Message> longHistory(String toolMarker) {
        var call = new AssistantMessage.ToolCall("call-1", "function", "search_domain_knowledge",
                "{\"query\":\"库存积压\"}");
        List<Message> messages = new ArrayList<>();
        messages.add(new UserMessage("第一轮问题"));
        messages.add(AssistantMessage.builder().content("先检索").toolCalls(List.of(call)).build());
        messages.add(ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse("call-1", "search_domain_knowledge",
                        "工具检索结果" + toolMarker))).build());
        messages.add(new AssistantMessage("第一轮最终回答"));
        for (int index = 0; index < 4; index++) {
            messages.add(new UserMessage("历史问题" + index + "很长的内容".repeat(80)));
            messages.add(new AssistantMessage("历史回答" + index + "很长的内容".repeat(80)));
        }
        return List.copyOf(messages);
    }

    private AiContextProperties compressionProperties() {
        return new AiContextProperties(true, 100, 20, 2, false,
                "flash", 60, 4000, 10_000, 1000, 2000);
    }

    @Test
    void s09DomainKnowledgeCountsInBudgetStaysOutOfSummaryToolMessagesCompressibleAndRedisRestores() throws Exception {
        var redis = redis();
        try {
            var saver = saver(redis);
            List<Prompt> mainPrompts = new CopyOnWriteArrayList<>();
            List<Prompt> summaryPrompts = new CopyOnWriteArrayList<>();
            ChatModel mainModel = mock(ChatModel.class);
            when(mainModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
                mainPrompts.add(invocation.getArgument(0));
                return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("已参考领域知识回答")))));
            });
            ChatModel summaryModel = mock(ChatModel.class);
            when(summaryModel.call(any(Prompt.class))).thenAnswer(invocation -> {
                summaryPrompts.add(invocation.getArgument(0));
                return new ChatResponse(List.of(new Generation(new AssistantMessage(SUMMARY))));
            });
            var hook = new ContextCompressionHook(summaryModel, compressionProperties(), "请输出结构摘要", null);
            var agent = ReactAgent.builder().name("domain-v2-s09").model(mainModel).systemPrompt("基础提示")
                    .hooks(new DomainStateHook(), hook)
                    .interceptors(new DomainKnowledgeInterceptor(DomainKnowledgeRuntime.AGENT_MAIN))
                    .saver(saver).releaseThread(false).build();
            String threadId = "domain-v2-s09:" + UUID.randomUUID();
            var config = RunnableConfig.builder().threadId(threadId).build();
            String marker = "前置知识正文标记S09";
            var runtime = new DomainKnowledgeRuntime(DomainKnowledgeRuntime.AGENT_MAIN,
                    Map.of(301L, block(301, marker)), 17000, 2000, List.of(), true,
                    Set.of(301L), Set.of(), Set.of());
            var runConfig = RunnableConfig.builder(config)
                    .addMetadata(DomainKnowledgeRuntime.METADATA_KEY, runtime).build();

            // 直接验证领域知识 Token 计入压缩预算：纯历史低于阈值，加入领域知识后越过阈值。
            List<Message> thresholdMessages = longHistory("TOKENCHECK");
            int messageTokens = TokenEstimator.estimate(thresholdMessages);
            int knowledgeTokens = runtime.rendered().tokens();
            assertThat(knowledgeTokens).isGreaterThan(1);
            var countingHook = new ContextCompressionHook(summaryModel,
                    new AiContextProperties(true, messageTokens + 1, 20, 2, false,
                            "flash", 60, 4000, 10_000, 1000, 2000),
                    "请输出结构摘要", null);
            assertThat(compressed(countingHook.beforeModel(thresholdMessages,
                    RunnableConfig.builder().threadId(threadId + "-count").build()))).isNull();
            List<Message> counted = compressed(countingHook.beforeModel(thresholdMessages,
                    RunnableConfig.builder().threadId(threadId + "-count")
                            .addMetadata(DomainKnowledgeRuntime.METADATA_KEY, runtime).build()));
            assertThat(counted).isNotNull();
            assertThat(counted.getFirst().getText()).startsWith(ContextCompressionHook.SUMMARY_PREFIX);
            assertThat(summaryPrompts).isNotEmpty();
            String thresholdSummaryInput = summaryPrompts.getFirst().getInstructions().stream()
                    .map(Message::getText).reduce("", (left, right) -> left + "\n" + right);
            assertThat(thresholdSummaryInput).doesNotContain(marker);
            summaryPrompts.clear();
            mainPrompts.clear();
            agent.stream("初始问题", runConfig).collectList().block(Duration.ofSeconds(20));
            assertThat(mainPrompts.getFirst().getSystemMessage().getText()).contains(marker);
            // 模拟会话累积长历史（含工具消息），触发压缩。
            List<Message> history = longHistory("ABC");
            agent.getAndCompileGraph().updateState(config, Map.of("messages", history));
            agent.stream("继续分析", runConfig).collectList().block(Duration.ofSeconds(20));
            assertThat(summaryPrompts).isNotEmpty();
            Prompt summaryPrompt = summaryPrompts.getFirst();
            String summaryInput = summaryPrompt.getInstructions().stream().map(Message::getText)
                    .reduce("", (left, right) -> left + "\n" + right);
            assertThat(summaryPrompt.getSystemMessage().getText()).doesNotContain(marker, "【领域知识使用说明】");
            assertThat(summaryInput).doesNotContain(marker, "【领域知识使用说明】");
            // 工具消息已进入正常压缩转录；摘要结果替换旧历史。
            assertThat(summaryInput).contains("工具检索结果ABC");
            var checkpoint = saver.get(config).orElseThrow();
            assertThat(checkpoint.getState().get("messages").toString()).contains(ContextCompressionHook.SUMMARY_PREFIX);
            Map<Long, DomainKnowledgeBlock> restored = DomainContextState.read(
                    checkpoint.getState().get(DomainKnowledgeRuntime.STATE_KEY), MAPPER);
            assertThat(restored).containsOnlyKeys(301L);
            assertThat(restored.get(301L).content()).isEqualTo(marker);
            // 压缩后主模型请求仍重新注入完整领域知识区。
            assertThat(mainPrompts.getLast().getSystemMessage().getText()).contains(marker, "【领域知识使用说明】");

            // 重建 RedisSaver 模拟恢复。
            var restarted = saver(redis);
            var recovered = restarted.get(config).orElseThrow();
            Map<Long, DomainKnowledgeBlock> recoveredMap = DomainContextState.read(
                    recovered.getState().get(DomainKnowledgeRuntime.STATE_KEY), MAPPER);
            assertThat(recoveredMap).containsOnlyKeys(301L);
            assertThat(recoveredMap.get(301L).content()).isEqualTo(marker);
        } finally {
            redis.shutdown();
        }
    }

    @SuppressWarnings("unchecked")
    private static List<Message> compressed(AgentCommand command) {
        if (command == null) {
            return null;
        }
        try {
            Field field = AgentCommand.class.getDeclaredField("messages");
            field.setAccessible(true);
            return (List<Message>) field.get(command);
        } catch (ReflectiveOperationException error) {
            throw new IllegalStateException(error);
        }
    }

    @Test
    void s09TwoSessionsConcurrentCompressionAndRedisRestoreDoNotCrossTalk() throws Exception {
        var redis = redis();
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var saver = saver(redis);
            List<Prompt> captured = Collections.synchronizedList(new ArrayList<>());
            List<Prompt> summaryCaptured = new CopyOnWriteArrayList<>();
            AtomicBoolean concurrent = new AtomicBoolean(false);
            ChatModel mainModel = mock(ChatModel.class);
            when(mainModel.stream(any(Prompt.class))).thenAnswer(invocation -> {
                Prompt prompt = invocation.getArgument(0);
                if (concurrent.get()) {
                    captured.add(prompt);
                }
                return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("回答")))));
            });
            ChatModel summaryModel = mock(ChatModel.class);
            when(summaryModel.call(any(Prompt.class))).thenAnswer(invocation -> {
                Prompt prompt = invocation.getArgument(0);
                if (concurrent.get()) {
                    summaryCaptured.add(prompt);
                }
                Thread.sleep(60);
                return new ChatResponse(List.of(new Generation(new AssistantMessage(SUMMARY))));
            });
            var hook = new ContextCompressionHook(summaryModel, compressionProperties(), "请输出结构摘要", null);
            var agent = ReactAgent.builder().name("domain-v2-s09-concurrent").model(mainModel).systemPrompt("基础提示")
                    .hooks(new DomainStateHook(), hook)
                    .interceptors(new DomainKnowledgeInterceptor(DomainKnowledgeRuntime.AGENT_MAIN))
                    .saver(saver).releaseThread(false).build();
            String threadA = "domain-v2-s09-a:" + UUID.randomUUID();
            String threadB = "domain-v2-s09-b:" + UUID.randomUUID();
            var baseA = RunnableConfig.builder().threadId(threadA).build();
            var baseB = RunnableConfig.builder().threadId(threadB).build();
            var runtimeA = new DomainKnowledgeRuntime(DomainKnowledgeRuntime.AGENT_MAIN,
                    Map.of(1L, block(1, "会话A专属前置知识")), 17000, 2000, List.of(), true,
                    Set.of(1L), Set.of(), Set.of());
            var runtimeB = new DomainKnowledgeRuntime(DomainKnowledgeRuntime.AGENT_MAIN,
                    Map.of(2L, block(2, "会话B专属前置知识")), 17000, 2000, List.of(), true,
                    Set.of(2L), Set.of(), Set.of());
            var runA = RunnableConfig.builder(baseA).addMetadata(DomainKnowledgeRuntime.METADATA_KEY, runtimeA).build();
            var runB = RunnableConfig.builder(baseB).addMetadata(DomainKnowledgeRuntime.METADATA_KEY, runtimeB).build();
            agent.stream("预热A", runA).collectList().block(Duration.ofSeconds(20));
            agent.stream("预热B", runB).collectList().block(Duration.ofSeconds(20));
            agent.getAndCompileGraph().updateState(baseA, Map.of("messages", longHistory("A工具")));
            agent.getAndCompileGraph().updateState(baseB, Map.of("messages", longHistory("B工具")));
            concurrent.set(true);
            Future<?> futureA = executor.submit(() -> agent.stream("同一个并发问题", runA)
                    .collectList().block(Duration.ofSeconds(30)));
            Future<?> futureB = executor.submit(() -> agent.stream("同一个并发问题", runB)
                    .collectList().block(Duration.ofSeconds(30)));
            futureA.get();
            futureB.get();
            assertThat(captured).hasSize(2);
            assertThat(captured).anyMatch(prompt -> prompt.getSystemMessage().getText().contains("会话A专属前置知识")
                    && !prompt.getSystemMessage().getText().contains("会话B专属前置知识"));
            assertThat(captured).anyMatch(prompt -> prompt.getSystemMessage().getText().contains("会话B专属前置知识")
                    && !prompt.getSystemMessage().getText().contains("会话A专属前置知识"));
            assertThat(summaryCaptured).hasSizeGreaterThanOrEqualTo(2);
            for (Prompt prompt : summaryCaptured) {
                String text = prompt.getInstructions().stream().map(Message::getText)
                        .reduce("", (left, right) -> left + "\n" + right);
                assertThat(text).doesNotContain("会话A专属前置知识", "会话B专属前置知识");
            }
            var restarted = saver(redis);
            Map<Long, DomainKnowledgeBlock> restoredA = DomainContextState.read(restarted.get(baseA).orElseThrow()
                    .getState().get(DomainKnowledgeRuntime.STATE_KEY), MAPPER);
            Map<Long, DomainKnowledgeBlock> restoredB = DomainContextState.read(restarted.get(baseB).orElseThrow()
                    .getState().get(DomainKnowledgeRuntime.STATE_KEY), MAPPER);
            assertThat(restoredA.keySet()).containsExactly(1L);
            assertThat(restoredB.keySet()).containsExactly(2L);
        } finally {
            executor.shutdownNow();
            redis.shutdown();
        }
    }
}
