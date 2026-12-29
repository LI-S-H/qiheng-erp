package com.qiheng.erp.ai.agent.knowledge.guard;

import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.ReactAgent;
import com.alibaba.cloud.ai.graph.agent.hook.hip.HumanInTheLoopHook;
import com.alibaba.cloud.ai.graph.agent.hook.hip.ToolConfig;
import com.alibaba.cloud.ai.graph.checkpoint.savers.MemorySaver;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.hook.ProcessKnowledgeGuardHook;
import com.qiheng.erp.ai.agent.knowledge.hook.ProcessStateHook;
import com.qiheng.erp.ai.agent.knowledge.interceptor.ProcessKnowledgeInterceptor;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.annotation.Tool;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 真实图调用链：规则缺失时门禁 Hook 拦截写工具、返回 ToolResponse、不执行工具也不进入 HITL。 */
class ProcessKnowledgeGuardGraphTest {

    private static final String TOOL = "prepare_purchase_order_draft";

    static class PurchaseTool {
        final AtomicInteger executed = new AtomicInteger();

        @Tool(name = TOOL, description = "测试采购草稿工具")
        public String prepare() {
            executed.incrementAndGet();
            return "已创建";
        }
    }

    private static AiProcessKnowledge rule(long id, String type, String name, int version, String content) {
        return new AiProcessKnowledge().setId(id).setKnowledgeType(type)
                .setProcessCode("PURCHASE_ORDER").setOperationCode("OPERATION".equals(type) ? "CREATE" : "")
                .setName(name).setAliases(List.of()).setDescription("说明").setContent(content)
                .setVersion(version).setStatus(1);
    }

    @Test
    void guardHookBlocksBeforeHitlAndNextModelSeesRulesInToolResponseAndSystem() throws Exception {
        AiProcessKnowledgeMapper mapper = mock(AiProcessKnowledgeMapper.class);
        when(mapper.selectEnabledRules("PURCHASE_ORDER", "CREATE")).thenReturn(List.of(
                rule(3001, "PROCESS", "采购订单流程", 1, "采购订单完整流程规则"),
                rule(3002, "OPERATION", "创建采购订单", 1, "创建采购订单操作规则正文")));
        var properties = new AiProcessKnowledgeProperties(true, "ai_process_knowledge", null, null, null, null,
                null, new AiProcessKnowledgeProperties.Context(10000, 2000, 6000), null);
        var guard = new ProcessKnowledgeGuard(mapper, new ProcessOperationRegistry(null), properties);
        var tool = new PurchaseTool();
        List<Prompt> prompts = new CopyOnWriteArrayList<>();
        var turns = new AtomicInteger();
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            prompts.add(invocation.getArgument(0));
            if (turns.getAndIncrement() == 0) {
                var call = new AssistantMessage.ToolCall("call-1", "function", TOOL,
                        "{\"request\":{\"supplierId\":\"5\",\"warehouseId\":\"6\",\"items\":[]}}");
                return reactor.core.publisher.Flux.just(new ChatResponse(List.of(new Generation(
                        AssistantMessage.builder().content("准备创建").toolCalls(List.of(call)).build()))));
            }
            return reactor.core.publisher.Flux.just(new ChatResponse(List.of(new Generation(
                    new AssistantMessage("已阅读规则")))));
        });
        var runtime = new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN, Map.of(), 10000, 2000,
                List.of(), true, java.util.Set.of(), java.util.Set.of(), List.of());
        var agent = ReactAgent.builder().name("guard-graph").model(model).systemPrompt("你是主智能体。")
                .methodTools(tool)
                .hooks(new ProcessStateHook(), new ProcessKnowledgeGuardHook(guard, new com.fasterxml.jackson.databind.ObjectMapper(), null),
                        HumanInTheLoopHook.builder().approvalOn(TOOL, ToolConfig.builder().build()).build())
                .interceptors(new ProcessKnowledgeInterceptor(ProcessKnowledgeRuntime.AGENT_MAIN))
                .saver(new MemorySaver()).releaseThread(false).build();
        var config = RunnableConfig.builder().threadId("guard-graph:" + UUID.randomUUID())
                .addMetadata(ProcessKnowledgeRuntime.METADATA_KEY, runtime)
                .addMetadata(AgentToolContext.TRUSTED_CONTEXT, new AgentToolContext(7L, 9L, "2026-12-30"))
                .addMetadata("runId", "run-graph").build();

        agent.stream("帮我创建采购订单", config).collectList().block(Duration.ofSeconds(30));

        assertThat(tool.executed.get()).isZero();
        assertThat(prompts).hasSize(2);
        // 第二次模型请求已包含 NEED_PREREQUISITE_KNOWLEDGE 工具结果
        boolean hasNeedResponse = prompts.get(1).getInstructions().stream()
                .filter(ToolResponseMessage.class::isInstance)
                .map(ToolResponseMessage.class::cast)
                .flatMap(message -> message.getResponses().stream())
                .anyMatch(response -> response.responseData().contains("NEED_PREREQUISITE_KNOWLEDGE")
                        && response.responseData().contains("创建采购订单操作规则正文"));
        assertThat(hasNeedResponse).isTrue();
        // 规则已受控进入运行时 Map，第二次模型 System 已注入
        assertThat(runtime.contextMap()).containsOnlyKeys(3001L, 3002L);
        String secondSystem = prompts.get(1).getSystemMessage() == null ? ""
                : prompts.get(1).getSystemMessage().getText();
        assertThat(secondSystem).contains("【ERP 操作流程知识】", "创建采购订单操作规则正文");
    }

    @Test
    void permissionDeniedCallIsNotReplacedByKnowledgeGuardResponse() throws Exception {
        AiProcessKnowledgeMapper mapper = mock(AiProcessKnowledgeMapper.class);
        when(mapper.selectEnabledRules("PURCHASE_ORDER", "CREATE")).thenReturn(List.of(
                rule(3001, "PROCESS", "采购订单流程", 1, "采购订单完整流程规则"),
                rule(3002, "OPERATION", "创建采购订单", 1, "创建采购订单操作规则正文")));
        var properties = new AiProcessKnowledgeProperties(true, "ai_process_knowledge", null, null, null, null,
                null, new AiProcessKnowledgeProperties.Context(10000, 2000, 6000), null);
        var guard = new ProcessKnowledgeGuard(mapper, new ProcessOperationRegistry(null), properties);
        com.qiheng.erp.security.service.LoginUserService users =
                mock(com.qiheng.erp.security.service.LoginUserService.class);
        var user = new com.qiheng.erp.security.domain.dto.LoginUser();
        user.setPermissionCodes(List.of("ai:assistant:use"));
        when(users.findByUserId(7L)).thenReturn(user);
        var returnOrders = mock(com.qiheng.erp.returnorder.service.IReturnOrderService.class);
        List<String> systems = new CopyOnWriteArrayList<>();
        var turns = new AtomicInteger();
        ChatModel model = mock(ChatModel.class);
        when(model.stream(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            systems.add(prompt.getSystemMessage() == null ? "" : prompt.getSystemMessage().getText());
            if (turns.getAndIncrement() == 0) {
                var call = new AssistantMessage.ToolCall("call-p", "function", "cancel_purchase_order",
                        "{\"request\":{\"orderId\":\"1001\"}}");
                return reactor.core.publisher.Flux.just(new ChatResponse(List.of(new Generation(
                        AssistantMessage.builder().content("准备取消").toolCalls(List.of(call)).build()))));
            }
            return reactor.core.publisher.Flux.just(new ChatResponse(List.of(new Generation(
                    new AssistantMessage("无权限")))));
        });
        var runtime = new ProcessKnowledgeRuntime(ProcessKnowledgeRuntime.AGENT_MAIN, Map.of(), 10000, 2000,
                List.of(), true, java.util.Set.of(), java.util.Set.of(), List.of());
        var agent = ReactAgent.builder().name("guard-permission-graph").model(model).systemPrompt("你是主智能体。")
                .methodTools(new CancelTool())
                .hooks(new ProcessStateHook(), new com.qiheng.erp.ai.agent.main.OrderToolPermissionHook(users,
                                returnOrders),
                        new ProcessKnowledgeGuardHook(guard, new com.fasterxml.jackson.databind.ObjectMapper(), null),
                        HumanInTheLoopHook.builder().approvalOn("cancel_purchase_order", ToolConfig.builder().build())
                                .build())
                .saver(new MemorySaver()).releaseThread(false).build();
        var config = RunnableConfig.builder().threadId("guard-permission:" + UUID.randomUUID())
                .addMetadata(ProcessKnowledgeRuntime.METADATA_KEY, runtime)
                .addMetadata(AgentToolContext.TRUSTED_CONTEXT, new AgentToolContext(7L, 9L, "2026-12-30"))
                .addMetadata("runId", "run-permission").build();
        agent.stream("取消采购订单", config).collectList().block(Duration.ofSeconds(30));

        // 权限拒绝时门禁不应查询规则，也不能用 NEED_PREREQUISITE_KNOWLEDGE 覆盖权限提示
        org.mockito.Mockito.verify(mapper, org.mockito.Mockito.never())
                .selectEnabledRules(any(), any());
        assertThat(runtime.contextMap()).isEmpty();
        assertThat(systems).hasSize(2);
    }

    static class CancelTool {
        @Tool(name = "cancel_purchase_order", description = "测试取消工具")
        public String cancel() {
            throw new AssertionError("不应执行");
        }
    }
}
