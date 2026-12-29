package com.qiheng.erp.ai.agent.main;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.checkpoint.savers.redis.RedisSaver;
import com.alibaba.cloud.ai.graph.serializer.plain_text.jackson.SpringAIJacksonStateSerializer;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.context.KnowledgeOmissionState;
import com.qiheng.erp.ai.agent.knowledge.hook.KnowledgeOmissionStateHook;
import com.qiheng.erp.ai.agent.knowledge.hook.ProcessStateHook;
import com.qiheng.erp.ai.agent.knowledge.interceptor.ProcessKnowledgeInterceptor;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessContextState;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessKnowledgeService;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessQueryRewriter;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessRetrievalService;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.redisson.Redisson;
import org.redisson.config.Config;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 真实 RedisSaver 持久化 processContext，并在重建 Saver/Agent 后复核恢复与注入。 */
@EnabledIfEnvironmentVariable(named = "ERP_PROCESS_REDIS_IT", matches = "true")
class ProcessKnowledgeRedisIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final AiProcessKnowledgeProperties PROPERTIES = new AiProcessKnowledgeProperties(true,
            "ai_process_knowledge", null, null, null, null, null,
            new AiProcessKnowledgeProperties.Context(10000, 2000, 6000), null);

    private ReactAgent agent(ChatModel model, RedisSaver saver) {
        return ReactAgent.builder().name("process-redis-it").model(model).systemPrompt("你是启衡 ERP 主智能体。")
                .hooks(new ProcessStateHook(), new KnowledgeOmissionStateHook())
                .interceptors(new ProcessKnowledgeInterceptor(ProcessKnowledgeRuntime.AGENT_MAIN))
                .saver(saver).releaseThread(false).build();
    }

    private ProcessKnowledge knowledge(long id, String name, String content, int version, int status) {
        return new ProcessKnowledge(id, "PROCESS", "PURCHASE_ORDER", "", name, List.of(), "说明", content,
                version, status);
    }

    @Test
    void persistsProcessContextAcrossRedisSaverRebuildAndRevalidatesOnRestore() throws Exception {
        Config redisConfig = new Config();
        redisConfig.useSingleServer().setAddress(System.getenv().getOrDefault("ERP_PROCESS_REDIS_URL",
                "redis://127.0.0.1:6379"));
        var redis = Redisson.create(redisConfig);
        try {
            var saver = RedisSaver.builder().redisson(redis)
                    .stateSerializer(new SpringAIJacksonStateSerializer(OverAllState::new)).build();
            List<String> prompts = new CopyOnWriteArrayList<>();
            ChatModel model = mock(ChatModel.class);
            when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
                Prompt prompt = invocation.getArgument(0);
                prompts.add(prompt.getSystemMessage() == null ? "" : prompt.getSystemMessage().getText());
                return Flux.just(new ChatResponse(List.of(new Generation(new AssistantMessage("完成")))));
            });
            var config = RunnableConfig.builder().threadId("process-redis-it:" + UUID.randomUUID()).build();
            var firstRuntime = new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN, Map.of(
                    3001L, knowledge(3001, "采购订单流程", "旧版采购订单流程", 1, 1),
                    3002L, knowledge(3002, "取消采购订单", "取消采购订单旧规则", 1, 1)), 10000, 2000,
                    List.of(), true, java.util.Set.of(3001L, 3002L), java.util.Set.of(), List.of());
            var omission = KnowledgeOmissionState.empty().withPrompted(KnowledgeOmissionState.PROCESS, 3005, 3);
            agent(model, saver).stream("帮我取消采购订单", RunnableConfig.builder(config)
                    .addMetadata(ProcessKnowledgeRuntime.METADATA_KEY, firstRuntime)
                    .addMetadata(KnowledgeOmissionState.METADATA_KEY, omission).build())
                    .collectList().block(Duration.ofSeconds(20));

            var stored = saver.get(config).orElseThrow();
            Object rawState = stored.getState().get(ProcessKnowledgeRuntime.STATE_KEY);
            Map<Long, ProcessKnowledge> restoredFromRedis = ProcessContextState.read(rawState, MAPPER);
            assertThat(restoredFromRedis).containsOnlyKeys(3001L, 3002L);
            assertThat(restoredFromRedis.get(3001L).content()).isEqualTo("旧版采购订单流程");
            assertThat(prompts.getFirst()).contains("【ERP 操作流程知识】", "旧版采购订单流程", "取消采购订单旧规则");
            var restoredOmission = KnowledgeOmissionState.read(
                    stored.getState().get(KnowledgeOmissionState.STATE_KEY));
            assertThat(restoredOmission.version(KnowledgeOmissionState.PROCESS, 3005)).hasValue(3);

            // 模拟进程重启：新 Redisson/Saver/Agent 读取同一 Redis 检查点
            var restartedSaver = RedisSaver.builder().redisson(redis)
                    .stateSerializer(new SpringAIJacksonStateSerializer(OverAllState::new)).build();
            Object persistedState = restartedSaver.get(config).orElseThrow().getState()
                    .get(ProcessKnowledgeRuntime.STATE_KEY);
            AiProcessKnowledgeMapper mapper = mock(AiProcessKnowledgeMapper.class);
            when(mapper.selectAnyByIds(anyCollection())).thenReturn(List.of(
                    new AiProcessKnowledge().setId(3001L).setKnowledgeType("PROCESS")
                            .setProcessCode("PURCHASE_ORDER").setOperationCode("").setName("采购订单流程")
                            .setAliases(List.of()).setDescription("说明").setContent("更新后的采购订单流程")
                            .setVersion(2).setStatus(1),
                    new AiProcessKnowledge().setId(3002L).setKnowledgeType("OPERATION")
                            .setProcessCode("PURCHASE_ORDER").setOperationCode("CANCEL").setName("取消采购订单")
                            .setAliases(List.of()).setDescription("说明").setContent("已停用规则")
                            .setVersion(2).setStatus(0)));
            var service = new ProcessKnowledgeService(PROPERTIES, mapper, mock(ProcessQueryRewriter.class),
                    mock(ProcessRetrievalService.class), MAPPER);
            var revalidated = service.revalidateOnly(persistedState);
            assertThat(revalidated.processContext()).containsOnlyKeys(3001L);
            var restartedOmission = KnowledgeOmissionState.read(restartedSaver.get(config).orElseThrow()
                    .getState().get(KnowledgeOmissionState.STATE_KEY));
            assertThat(restartedOmission.version(KnowledgeOmissionState.PROCESS, 3005)).hasValue(3);
            assertThat(revalidated.processContext().get(3001L).version()).isEqualTo(2);
            assertThat(revalidated.processContext().get(3001L).content()).isEqualTo("更新后的采购订单流程");

            ProcessKnowledgeRuntime secondRuntime = ProcessKnowledgeRuntime.from(revalidated);
            agent(model, restartedSaver).stream("继续", RunnableConfig.builder(config)
                    .addMetadata(ProcessKnowledgeRuntime.METADATA_KEY, secondRuntime).build())
                    .collectList().block(Duration.ofSeconds(20));
            assertThat(prompts).hasSize(2);
            assertThat(prompts.get(1)).contains("更新后的采购订单流程")
                    .doesNotContain("旧版采购订单流程", "取消采购订单旧规则", "已停用规则");
            var updatedState = restartedSaver.get(config).orElseThrow().getState()
                    .get(ProcessKnowledgeRuntime.STATE_KEY);
            Map<Long, ProcessKnowledge> finalMap = ProcessContextState.read(updatedState, MAPPER);
            assertThat(finalMap).containsOnlyKeys(3001L);
            assertThat(finalMap.get(3001L).version()).isEqualTo(2);
        } finally {
            redis.shutdown();
        }
    }
}
