package com.qiheng.erp.ai.business.forecast.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.analysis.AnalysisAgentService;
import com.qiheng.erp.ai.agent.runtime.interceptor.ToolJsonInterceptor;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.capability.python.PythonSandboxRuntime;
import com.qiheng.erp.ai.capability.python.AnalysisResultTool;
import com.qiheng.erp.ai.capability.python.PythonAnalysisTool;
import com.qiheng.erp.security.domain.dto.LoginUser;
import com.qiheng.erp.security.service.LoginUserService;
import java.nio.charset.StandardCharsets;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.core.io.ClassPathResource;

import com.qiheng.erp.ai.business.forecast.application.ForecastResultAssembler;
import com.qiheng.erp.ai.business.forecast.application.ForecastResultService;
/** 验证分析智能体实际注册并调用了 forecastDemand 工具。 */
class ForecastToolRegistrationTest {
    @Test
    void analysisAgentCallsRegisteredForecastTool() throws Exception {
        var model = mock(ChatModel.class);
        var calls = new AtomicInteger();
        when(model.call(any(Prompt.class))).thenAnswer(invocation -> {
            var message = calls.getAndIncrement() == 0
                    ? AssistantMessage.builder().content("先做预测").toolCalls(List.of(
                            new AssistantMessage.ToolCall("call-1", "function", "forecastDemand",
                                    "{\"forecastItems\":[{\"productId\":\"1001\",\"warehouseScope\":\"ALL\","
                                            + "\"method\":\"HOLT\"}],\"forecastPeriods\":7}")))
                    .build()
                    : new AssistantMessage("{\"completion\":\"COMPLETED\",\"summary\":\"完成\"}");
            return new ChatResponse(List.of(new Generation(message)));
        });

        var forecastResults = mock(ForecastResultService.class);
        var loginUsers = mock(LoginUserService.class);
        var user = new LoginUser();
        user.setUserId(7L);
        user.setPermissionCodes(List.of("*"));
        when(loginUsers.findByUserId(7L)).thenReturn(user);
        when(forecastResults.submitAndWait(eq(7L), any())).thenReturn(
                CompletableFuture.completedFuture(new ForecastResultAssembler.Response(
                        "COMPLETED", LocalDate.of(2026, 12, 8), List.of())));

        var mapper = new ObjectMapper();
        var prompt = new ClassPathResource("prompts/analysis-agent.md")
                .getContentAsString(StandardCharsets.UTF_8);
        var service = new AnalysisAgentService(model, mock(PythonAnalysisTool.class),
                mock(PythonSandboxRuntime.class), prompt, mock(AiAgentTraceMapper.class), mapper,
                null, null, new ToolJsonInterceptor(mapper), null, mock(AnalysisResultTool.class),
                null, null, null, null, null, null, null,
                new ForecastAnalysisTool(forecastResults, loginUsers));

        assertThat(service.analyze("预测商品 1001 未来 7 天销量", new AgentToolContext(7L, 11L)))
                .isEqualTo("完成");
        verify(forecastResults).submitAndWait(eq(7L), any());
    }
}
