package com.qiheng.erp.ai.api.forecast;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.when;

import cn.dev33.satoken.stp.StpUtil;
import com.qiheng.erp.common.exception.BizException;
import com.qiheng.erp.security.context.UserContext;
import com.qiheng.erp.security.domain.dto.LoginUser;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.request.MockMvcRequestBuilders;
import org.springframework.test.web.servlet.result.MockMvcResultMatchers;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import com.qiheng.erp.ai.business.forecast.application.ForecastResultAssembler;
import com.qiheng.erp.ai.business.forecast.application.ForecastResultService;
import com.qiheng.erp.ai.business.forecast.domain.ForecastModels;
import com.qiheng.erp.ai.business.forecast.domain.ForecastRetryableException;
class ForecastControllerTest {
    @Test
    void resultsWaitUsesBoundedAsyncTimeoutAndReleasesWaiterOnDisconnect() throws Exception {
        var results = mock(ForecastResultService.class);
        var waiting = new CompletableFuture<ForecastResultAssembler.Response>();
        when(results.submitAndWait(eq(123L), any())).thenReturn(waiting);
        var controller = new ForecastController(results);
        var mvc = MockMvcBuilders.standaloneSetup(controller).build();
        var user = new LoginUser();
        user.setUserId(123L);
        try (var permissions = mockStatic(StpUtil.class); var context = mockStatic(UserContext.class)) {
            context.when(UserContext::requireCurrentUser).thenReturn(user);
            var request = mvc.perform(MockMvcRequestBuilders.post("/dashboard/forecast/results")
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"forecastItems\":[{\"productId\":\"1\",\"warehouseScope\":\"ALL\",\"method\":\"HOLT\"}],"
                                    + "\"forecastPeriods\":7,\"forceRefresh\":false}"))
                    .andExpect(MockMvcResultMatchers.request().asyncStarted())
                    .andReturn().getRequest();
            assertThat(request.getAsyncContext().getTimeout()).isEqualTo(450000L);
            request.getAsyncContext().complete();
            assertThat(waiting.isCancelled()).isTrue();
        }
    }

    @Test
    void mapsUnconfirmedTaskStateToRetryableOperationFailure() {
        var results = mock(ForecastResultService.class);
        var controller = new ForecastController(results);
        var item = new ForecastModels.ForecastItem("1", "ALL", null, "HOLT");
        when(results.submitAndWait(eq(123L), any()))
                .thenThrow(new ForecastRetryableException("预测任务状态已变化，请重试"));
        var user = new LoginUser();
        user.setUserId(123L);
        try (var permissions = mockStatic(StpUtil.class); var context = mockStatic(UserContext.class)) {
            context.when(UserContext::requireCurrentUser).thenReturn(user);
            assertThatThrownBy(() -> controller.results(
                    new ForecastResultService.Request(List.of(item), 7, false)))
                    .isInstanceOf(BizException.class)
                    .hasMessageContaining("预测任务状态已变化");
        }
    }
}
