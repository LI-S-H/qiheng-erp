package com.qiheng.erp.ai.capability.knowledge.domain;




import com.qiheng.erp.ai.agent.knowledge.hook.DomainStateHook;
import com.qiheng.erp.ai.agent.knowledge.interceptor.DomainKnowledgeInterceptor;
import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisSaver;
import com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.SpringAIJacksonStateSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 真实 RedisSaver 验证领域 State 序列化、提示注入、恢复和会话并发隔离。 */
@EnabledIfEnvironmentVariable(named = "ERP_DOMAIN_REDIS_TEST", matches = "true")
class DomainContextRedisTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private DomainKnowledgeBlock block(long id, String content) {
        return new DomainKnowledgeBlock(id, 10, 3, null, "标题" + id, "文档 > 标题" + id, content,
                com.qiheng.erp.search.domain.KnowledgeTextUtils.sha256(content), 10, 1, true);
    }

    @Test
    void stateSurvivesRedisRestartInjectionAndHidesToolShown() throws Exception {
        Config config = new Config();
        config.useSingleServer().setAddress(System.getenv().getOrDefault("ERP_DOMAIN_REDIS_URL",
                "redis://127.0.0.1:6379"));
        var redis = Redisson.create(config);
        try {
            var saver = RedisSaver.builder().redisson(redis)
                    .stateSerializer(new SpringAIJacksonStateSerializer(OverAllState::new)).build();
            CopyOnWriteArrayList<Prompt> captured = new CopyOnWriteArrayList<>();
            ChatModel model = mock(ChatModel.class);
            when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
                captured.add(invocation.getArgument(0));
                return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("已参考领域知识回答")))));
            });
            var agent = ReactAgent.builder().name("domain-context-redis-test").model(model).systemPrompt("主系统")
                    .hooks(new DomainStateHook())
                    .interceptors(new DomainKnowledgeInterceptor(DomainKnowledgeRuntime.AGENT_MAIN))
                    .saver(saver).releaseThread(false).build();
            String threadId = "domain-context:" + UUID.randomUUID();
            var configOuter = RunnableConfig.builder().threadId(threadId).build();
            Map<Long, DomainKnowledgeBlock> initial = new java.util.LinkedHashMap<>();
            initial.put(201L, block(201, "库存积压的完整父块正文"));
            initial.put(501L, block(501, "独立知识点正文"));
            var runtime = new DomainKnowledgeRuntime(DomainKnowledgeRuntime.AGENT_MAIN, initial, 17000, 2000,
                    List.of(), true, Set.of(501L), Set.of(201L), Set.of());
            var runConfig = RunnableConfig.builder(configOuter)
                    .addMetadata(DomainKnowledgeRuntime.METADATA_KEY, runtime).build();
            agent.stream("分析库存积压", runConfig).collectList().block(Duration.ofSeconds(20));

            Prompt prompt = captured.getFirst();
            String systemText = prompt.getSystemMessage() == null ? "" : prompt.getSystemMessage().getText();
            assertThat(systemText).contains("主系统", "【领域知识使用说明】", "库存积压的完整父块正文", "独立知识点正文");
            assertThat(prompt.getInstructions().stream().filter(UserMessage.class::isInstance)
                    .map(Message::getText)).noneMatch(text -> text != null && text.contains("【领域知识使用说明】"));

            var checkpoint = saver.get(configOuter).orElseThrow();
            Map<Long, DomainKnowledgeBlock> restored = DomainContextState.read(
                    checkpoint.getState().get(DomainKnowledgeRuntime.STATE_KEY), MAPPER);
            assertThat(restored).containsOnlyKeys(201L, 501L);
            assertThat(restored.get(201L).documentVersion()).isEqualTo(3);
            assertThat(restored.get(201L).content()).isEqualTo("库存积压的完整父块正文");

            var restartedSaver = RedisSaver.builder().redisson(redis)
                    .stateSerializer(new SpringAIJacksonStateSerializer(OverAllState::new)).build();
            var recovered = restartedSaver.get(configOuter).orElseThrow();
            Map<Long, DomainKnowledgeBlock> recoveredMap = DomainContextState.read(
                    recovered.getState().get(DomainKnowledgeRuntime.STATE_KEY), MAPPER);
            assertThat(recoveredMap.keySet()).containsExactly(201L, 501L);
            assertThat(saver.get(RunnableConfig.builder().threadId("domain-other:" + UUID.randomUUID()).build()))
                    .isEmpty();

            // 当前模型请求已由工具正文展示的块不重复进入系统提示
            runtime.markToolShown(List.of(501L));
            agent.stream("继续", runConfig).collectList().block(Duration.ofSeconds(20));
            String nextSystem = captured.getLast().getSystemMessage().getText();
            assertThat(nextSystem).contains("库存积压的完整父块正文").doesNotContain("独立知识点正文");
        } finally {
            redis.shutdown();
        }
    }

    @Test
    void twoSessionsKeepDomainKnowledgeIsolatedConcurrently() throws Exception {
        Config config = new Config();
        config.useSingleServer().setAddress(System.getenv().getOrDefault("ERP_DOMAIN_REDIS_URL",
                "redis://127.0.0.1:6379"));
        var redis = Redisson.create(config);
        ExecutorService executor = Executors.newFixedThreadPool(2);
        try {
            var saver = RedisSaver.builder().redisson(redis)
                    .stateSerializer(new SpringAIJacksonStateSerializer(OverAllState::new)).build();
            CopyOnWriteArrayList<Prompt> prompts = new CopyOnWriteArrayList<>();
            ChatModel model = mock(ChatModel.class);
            when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
                prompts.add(invocation.getArgument(0));
                return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("ok")))));
            });
            var agent = ReactAgent.builder().name("domain-context-isolation").model(model).systemPrompt("系统")
                    .hooks(new DomainStateHook())
                    .interceptors(new DomainKnowledgeInterceptor(DomainKnowledgeRuntime.AGENT_MAIN))
                    .saver(saver).releaseThread(false).build();
            String threadA = "domain-a:" + UUID.randomUUID();
            String threadB = "domain-b:" + UUID.randomUUID();
            var runtimeA = new DomainKnowledgeRuntime("MAIN", Map.of(1L, block(1, "会话A专属知识")), 17000);
            var runtimeB = new DomainKnowledgeRuntime("MAIN", Map.of(2L, block(2, "会话B专属知识")), 17000);
            Future<?> a = executor.submit(() -> agent.stream("问题A", RunnableConfig.builder().threadId(threadA)
                    .addMetadata(DomainKnowledgeRuntime.METADATA_KEY, runtimeA).build())
                    .collectList().block(Duration.ofSeconds(20)));
            Future<?> b = executor.submit(() -> agent.stream("问题B", RunnableConfig.builder().threadId(threadB)
                    .addMetadata(DomainKnowledgeRuntime.METADATA_KEY, runtimeB).build())
                    .collectList().block(Duration.ofSeconds(20)));
            a.get();
            b.get();
            assertThat(prompts).anyMatch(prompt -> prompt.getSystemMessage().getText().contains("会话A专属知识")
                    && !prompt.getSystemMessage().getText().contains("会话B专属知识"));
            assertThat(prompts).anyMatch(prompt -> prompt.getSystemMessage().getText().contains("会话B专属知识")
                    && !prompt.getSystemMessage().getText().contains("会话A专属知识"));
            Map<Long, DomainKnowledgeBlock> restoredA = DomainContextState.read(saver.get(
                    RunnableConfig.builder().threadId(threadA).build()).orElseThrow().getState()
                    .get(DomainKnowledgeRuntime.STATE_KEY), MAPPER);
            Map<Long, DomainKnowledgeBlock> restoredB = DomainContextState.read(saver.get(
                    RunnableConfig.builder().threadId(threadB).build()).orElseThrow().getState()
                    .get(DomainKnowledgeRuntime.STATE_KEY), MAPPER);
            assertThat(restoredA.keySet()).containsExactly(1L);
            assertThat(restoredB.keySet()).containsExactly(2L);
        } finally {
            executor.shutdownNow();
            redis.shutdown();
        }
    }
}
