package com.qiheng.erp.ai.forecast;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import cn.dev33.satoken.stp.StpUtil;
import com.qiheng.erp.common.exception.BizException;
import com.qiheng.erp.security.context.UserContext;
import com.qiheng.erp.security.domain.dto.LoginUser;
import java.util.List;
import java.time.LocalDate;
import java.math.BigDecimal;
import java.util.Map;
import com.qiheng.erp.ai.forecast.algorithm.ForecastAlgorithmResult;
import org.junit.jupiter.api.Test;

class ForecastControllerTest {
    @Test
    void resultsWaitUsesBoundedAsyncTimeoutAndReleasesWaiterOnDisconnect() throws Exception {
        var results = mock(ForecastResultService.class);
        var waiting = new java.util.concurrent.CompletableFuture<ForecastResultAssembler.Response>();
        when(results.submitAndWait(eq(123L), any())).thenReturn(waiting);
        var controller = new ForecastController(mock(ForecastLegacyService.class), mock(ForecastTaskService.class), results);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(controller).build();
        var user = new LoginUser();
        user.setUserId(123L);
        try (var permissions = mockStatic(StpUtil.class); var context = mockStatic(UserContext.class)) {
            context.when(UserContext::requireCurrentUser).thenReturn(user);
            var request = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders
                    .post("/dashboard/forecast/results")
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .content("{\"forecastItems\":[{\"productId\":\"1\",\"warehouseScope\":\"ALL\",\"method\":\"HOLT\"}],"
                            + "\"forecastPeriods\":7,\"forceRefresh\":false}"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted())
                    .andReturn().getRequest();
            assertThat(request.getAsyncContext().getTimeout()).isEqualTo(450000L);
            request.getAsyncContext().complete();
            assertThat(waiting.isCancelled()).isTrue();
        }
    }
    @Test
    void mapsUnconfirmedTaskStateToRetryableOperationFailure() {
        var results = mock(ForecastResultService.class);
        var controller = new ForecastController(mock(ForecastLegacyService.class), mock(ForecastTaskService.class), results);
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

    @Test
    void legacyForecastWaitsAsynchronouslyAndKeepsJsonStructure() throws Exception {
        var legacy = mock(ForecastLegacyService.class);
        var pending = new java.util.concurrent.CompletableFuture<ForecastModels.Response>();
        when(legacy.forecast(eq(123L), any())).thenReturn(pending);
        var mvc = org.springframework.test.web.servlet.setup.MockMvcBuilders.standaloneSetup(new ForecastController(legacy)).build();
        var user = new LoginUser();
        user.setUserId(123L);
        try (var permissions = mockStatic(StpUtil.class); var context = mockStatic(UserContext.class)) {
            context.when(UserContext::requireCurrentUser).thenReturn(user);
            var result = mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post("/dashboard/forecast")
                    .contentType(org.springframework.http.MediaType.APPLICATION_JSON)
                    .content("{\"objects\":[{\"productId\":\"1\",\"warehouseScope\":\"ALL\"}],\"method\":\"HOLT\",\"forecastPeriods\":7}"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.request().asyncStarted()).andReturn();
            pending.complete(new ForecastModels.Response("COMPLETED", LocalDate.of(2026, 12, 3), null, List.of()));
            mvc.perform(org.springframework.test.web.servlet.request.MockMvcRequestBuilders.asyncDispatch(result))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.status").value("COMPLETED"))
                    .andExpect(org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath("$.data.objects").isArray());
        }
    }
    @Test
    void successfulChartExplainsAlgorithmLimitationsAndMissingHistory() {
        var method = new ForecastModels.MethodResult("HOLT_WINTERS", "COMPLETED", "forecast-v3", Map.of(),
                List.of(), null, List.of("负数预测截断为零"), null);
        var object = new ForecastModels.ObjectResult("1", "商品", "ALL", null, null, null, "件", "COMPLETED",
                List.of(), List.of(method), List.of("最近 30 天历史出库单位不一致，无法展示历史曲线"));
        assertThat(ForecastModels.chartReason(object, method))
                .contains("负数预测截断为零", "无法展示历史曲线");
    }
    @Test
    void completedForecastExplainsWhyHistoryCurveIsUnavailable() {
        var service = mock(ForecastLegacyService.class);
        var controller = new ForecastController(service);
        var request = new ForecastModels.Request(List.of(new ForecastModels.ObjectRequest("1", "ALL", null)), "HOLT", 2);
        var method = new ForecastModels.MethodResult("HOLT", "COMPLETED", "v3", Map.of(), List.of(), null, List.of(), null);
        var obj = new ForecastModels.ObjectResult("1", "商品", "ALL", null, null, null, "件", "COMPLETED", List.of(), List.of(method),
                List.of("最近 30 天历史出库单位不一致，无法展示历史曲线"));
        when(service.forecast(123L, request)).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(new ForecastModels.Response("COMPLETED", LocalDate.of(2026, 12, 2), null, List.of(obj))));
        var user = new LoginUser(); user.setUserId(123L);
        try (var permissions = mockStatic(StpUtil.class); var context = mockStatic(UserContext.class)) {
            context.when(UserContext::requireCurrentUser).thenReturn(user);
            assertThat(controller.chart(request).join().getData().objects().getFirst().reason()).contains("单位不一致");
        }
    }
    @Test
    void fullResponseDoesNotExposeInternalAlgorithmVersionOrParameters() throws Exception {
        var method = new ForecastModels.MethodResult("HOLT", "COMPLETED", "internal-v3", Map.of("alpha", 0.3),
                List.of(), null, List.of(), null);
        var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules().writeValueAsString(method);
        assertThat(json).contains("HOLT").doesNotContain("algorithmVersion", "parameters", "internal-v3", "alpha");
    }
    @Test
    void chartPrefersMethodFailureOverGeneralHistoryNotes() {
        var service = mock(ForecastLegacyService.class);
        var controller = new ForecastController(service);
        var request = new ForecastModels.Request(List.of(new ForecastModels.ObjectRequest("1", "ALL", null)), "CROSTON", 2);
        var method = new ForecastModels.MethodResult("CROSTON", "INSUFFICIENT_DATA", "v1", Map.of(), List.of(), null, List.of("非零需求不足"), null);
        var obj = new ForecastModels.ObjectResult("1", "商品", "ALL", null, null, null, "件", "INSUFFICIENT_DATA", List.of(), List.of(method), List.of("无出库日期按零统计"));
        when(service.forecast(123L, request)).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(new ForecastModels.Response("INSUFFICIENT_DATA", LocalDate.of(2026, 12, 2), null, List.of(obj))));
        var user = new LoginUser(); user.setUserId(123L);
        try (var permissions = mockStatic(StpUtil.class); var context = mockStatic(UserContext.class)) {
            context.when(UserContext::requireCurrentUser).thenReturn(user);
            assertThat(controller.chart(request).join().getData().objects().getFirst().reason()).isEqualTo("非零需求不足");
        }
    }
    @Test
    void chartReturnsRecentHistoryForecastAndBacktestWithoutInternalMethodData() throws Exception {
        var service = mock(ForecastLegacyService.class);
        var controller = new ForecastController(service);
        var request = new ForecastModels.Request(List.of(new ForecastModels.ObjectRequest("1", "ALL", null)), "NAIVE", 2);
        var history = List.of(new ForecastModels.Point(LocalDate.of(2026, 10, 1), BigDecimal.ONE),
                new ForecastModels.Point(LocalDate.of(2026, 12, 2), BigDecimal.TEN));
        var forecast = List.of(new ForecastModels.Point(LocalDate.of(2026, 12, 3), BigDecimal.TEN));
        var backtest = new ForecastAlgorithmResult.Backtest("COMPLETED", 2, 3, BigDecimal.ONE, BigDecimal.ZERO, null, null);
        var method = new ForecastModels.MethodResult("NAIVE", "COMPLETED", "v1", Map.of(), forecast, backtest, List.of(), null);
        var obj = new ForecastModels.ObjectResult("1", "商品", "ALL", null, null, null, "件", "COMPLETED", history, List.of(method), List.of());
        when(service.forecast(123L, request)).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(new ForecastModels.Response("COMPLETED", LocalDate.of(2026, 12, 2), null, List.of(obj))));
        var user = new LoginUser(); user.setUserId(123L);
        try (var permissions = mockStatic(StpUtil.class); var context = mockStatic(UserContext.class)) {
            context.when(UserContext::requireCurrentUser).thenReturn(user);
            var result = controller.chart(request).join().getData();
            assertThat(result.objects().getFirst().history()).containsExactly(history.getLast());
            assertThat(result.objects().getFirst().forecast()).isEqualTo(forecast);
            assertThat(result.objects().getFirst().backtest()).isEqualTo(backtest);
            assertThat(new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules().writeValueAsString(result))
                    .contains("backtest").doesNotContain("parameters", "algorithmVersion");
            permissions.verify(() -> StpUtil.checkPermission("dashboard:overview:query"));
            permissions.verify(() -> StpUtil.checkPermission("product:query"));
            permissions.verify(() -> StpUtil.checkPermission("warehouse:query"));
            verify(service).forecast(123L, request);
        }
    }
    @Test
    void checksAllPermissionsAndUsesTrustedUser() {
        var service = mock(ForecastLegacyService.class);
        var controller = new ForecastController(service);
        var request = new ForecastModels.Request(List.of(new ForecastModels.ObjectRequest("1", "ALL", null)), "NAIVE", 3);
        var response = new ForecastModels.Response("COMPLETED", null, null, List.of());
        var user = new LoginUser();
        user.setUserId(123L);
        when(service.forecast(123L, request)).thenReturn(java.util.concurrent.CompletableFuture.completedFuture(response));
        try (var permissions = mockStatic(StpUtil.class); var context = mockStatic(UserContext.class)) {
            context.when(UserContext::requireCurrentUser).thenReturn(user);
            assertThat(controller.forecast(request).join().getData()).isEqualTo(response);
            permissions.verify(() -> StpUtil.checkPermission("dashboard:overview:query"));
            permissions.verify(() -> StpUtil.checkPermission("product:query"));
            permissions.verify(() -> StpUtil.checkPermission("warehouse:query"));
        }
    }

    @Test
    void rejectsFourObjectsBeforeCallingService() {
        var service = mock(ForecastLegacyService.class);
        var controller = new ForecastController(service);
        var item = new ForecastModels.ObjectRequest("1", "ALL", null);
        var request = new ForecastModels.Request(List.of(item, item, item, item), "NAIVE", 3);
        try (var permissions = mockStatic(StpUtil.class)) {
            assertThatThrownBy(() -> controller.forecast(request)).isInstanceOf(BizException.class);
            verify(service, never()).forecast(anyLong(), any());
        }
    }

    @Test
    void rejectsMoreThanThreeForecastItemsBeforeSubmittingTasks() {
        var results = mock(ForecastResultService.class);
        var controller = new ForecastController(mock(ForecastLegacyService.class), mock(ForecastTaskService.class), results);
        var item = new ForecastModels.ForecastItem("1", "ALL", null, "HOLT");
        var request = new ForecastResultService.Request(List.of(item, item, item, item), 7, false);
        var user = new LoginUser();
        user.setUserId(123L);
        try (var permissions = mockStatic(StpUtil.class); var context = mockStatic(UserContext.class)) {
            context.when(UserContext::requireCurrentUser).thenReturn(user);
            assertThatThrownBy(() -> controller.results(request)).isInstanceOf(BizException.class)
                    .hasMessageContaining("最多提交 3 个预测项");
            verify(results, never()).submitAndWait(anyLong(), any());
        }
    }
}
