package com.qiheng.erp.ai.agent.knowledge;

import com.alibaba.cloud.ai.graph.OverAllState;
import com.alibaba.cloud.ai.graph.RunnableConfig;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelCallHandler;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelRequest;
import com.alibaba.cloud.ai.graph.agent.interceptor.ModelResponse;
import com.qiheng.erp.ai.agent.knowledge.context.ProcessKnowledgeRuntime;
import com.qiheng.erp.ai.agent.knowledge.hook.ProcessStateHook;
import com.qiheng.erp.ai.agent.knowledge.interceptor.ProcessKnowledgeInterceptor;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

class ProcessKnowledgeInjectionTest {

    private static ProcessKnowledge knowledge(long id, String content) {
        return new ProcessKnowledge(id, "PROCESS", "PURCHASE_ORDER", "", "采购订单流程", List.of(), "说明",
                content, 1, 1);
    }

    private static ProcessKnowledgeRuntime runtime(String agentType, boolean replace) {
        return new ProcessKnowledgeRuntime(agentType, Map.of(3001L, knowledge(3001, "流程正文")), 10000, 2000,
                List.of(), replace, Set.of(3001L), Set.of(), List.of());
    }

    @Test
    void interceptorOnlyInjectsForMainAgentAndAvoidsDuplicateAppend() {
        var interceptor = new ProcessKnowledgeInterceptor(ProcessKnowledgeRuntime.AGENT_MAIN);
        var runtime = runtime(ProcessKnowledgeRuntime.AGENT_MAIN, true);
        var context = Map.<String, Object>of(ProcessKnowledgeRuntime.METADATA_KEY, runtime);
        ModelRequest request = ModelRequest.builder().messages(List.of(new AssistantMessage("x")))
                .systemMessage(new SystemMessage("系统提示")).context(context).build();
        java.util.concurrent.atomic.AtomicReference<ModelRequest> last = new java.util.concurrent.atomic.AtomicReference<>();
        ModelCallHandler handler = r -> {
            last.set(r);
            return ModelResponse.of(new AssistantMessage("ok"));
        };
        interceptor.interceptModel(request, handler);
        String injected = last.get().getSystemMessage().getText();
        assertThat(injected).contains("系统提示", "【ERP 操作流程知识】", "一、采购订单流程", "流程正文");

        // 已包含渲染正文时不重复追加
        ModelRequest already = ModelRequest.builder().messages(List.of(new AssistantMessage("x")))
                .systemMessage(new SystemMessage(injected)).context(context).build();
        interceptor.interceptModel(already, handler);
        assertThat(last.get().getSystemMessage().getText()).isEqualTo(injected);

        // 分析、SQL、报告智能体不注入
        var analysisInterceptor = new ProcessKnowledgeInterceptor("ANALYSIS");
        analysisInterceptor.interceptModel(request, handler);
        assertThat(last.get().getSystemMessage().getText()).isEqualTo("系统提示");

        // 非主智能体类型的运行时也不注入
        var foreign = new ProcessKnowledgeInterceptor(ProcessKnowledgeRuntime.AGENT_MAIN);
        var foreignRequest = ModelRequest.builder().messages(List.of(new AssistantMessage("x")))
                .systemMessage(new SystemMessage("系统提示"))
                .context(Map.of(ProcessKnowledgeRuntime.METADATA_KEY,
                        runtime("ANALYSIS", true))).build();
        foreign.interceptModel(foreignRequest, handler);
        assertThat(last.get().getSystemMessage().getText()).isEqualTo("系统提示");
    }

    @Test
    void stateHookWritesContextOnlyWhenStateReplace() {
        var hook = new ProcessStateHook();
        RunnableConfig keepOld = RunnableConfig.builder().threadId("t")
                .addMetadata(ProcessKnowledgeRuntime.METADATA_KEY, runtime("MAIN", false)).build();
        assertThat(hook.beforeAgent(new OverAllState(Map.of()), keepOld).join()).isEmpty();

        RunnableConfig write = RunnableConfig.builder().threadId("t")
                .addMetadata(ProcessKnowledgeRuntime.METADATA_KEY, runtime("MAIN", true)).build();
        Map<String, Object> update = hook.beforeAgent(new OverAllState(Map.of()), write).join();
        assertThat(update).containsKey(ProcessKnowledgeRuntime.STATE_KEY);
        Map<?, ?> stateUpdate = (Map<?, ?>) update.get(ProcessKnowledgeRuntime.STATE_KEY);
        assertThat(stateUpdate.keySet().contains(3001L)).isTrue();
        assertThat(hook.getKeyStrategys()).containsKey(ProcessKnowledgeRuntime.STATE_KEY);
        assertThat(hook.beforeAgent(new OverAllState(Map.of()),
                RunnableConfig.builder().threadId("t").build()).join()).isEmpty();
    }

    @Test
    void runtimeTracksToolShownVersionsAndCompressionClearsThem() {
        var runtime = runtime("MAIN", true);
        assertThat(runtime.visibleVersions()).containsEntry(3001L, 1);
        runtime.markToolShown(Map.of(3002L, 2));
        assertThat(runtime.visibleVersions()).containsEntry(3001L, 1).containsEntry(3002L, 2);
        runtime.clearToolShown();
        assertThat(runtime.visibleVersions()).containsOnlyKeys(3001L);
        assertThat(runtime.toolShownVersions()).isEmpty();
    }
}
