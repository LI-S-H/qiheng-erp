package com.qiheng.erp.ai.business.forecast.tool;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.ai.business.forecast.tool.ForecastAnalysisTool.ForecastItemInput;
import com.qiheng.erp.ai.business.forecast.algorithm.ForecastAlgorithmResult;
import com.qiheng.erp.common.exception.BizException;
import com.qiheng.erp.common.exception.ErrorCode;
import com.qiheng.erp.security.domain.dto.LoginUser;
import com.qiheng.erp.security.service.LoginUserService;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.test.util.ReflectionTestUtils;

import com.qiheng.erp.ai.business.forecast.application.ForecastResultAssembler;
import com.qiheng.erp.ai.business.forecast.application.ForecastResultService;
import com.qiheng.erp.ai.business.forecast.domain.ForecastModels;
import com.qiheng.erp.ai.business.forecast.domain.ForecastRetryableException;
class ForecastAnalysisToolTest {
    private static final long USER_ID = 7L;
    private final ForecastResultService results = mock(ForecastResultService.class);
    private final LoginUserService users = mock(LoginUserService.class);
    private final ForecastAnalysisTool tool = new ForecastAnalysisTool(results, users);
    private final ToolContext context = new ToolContext(Map.of(
            AgentToolContext.CONTEXT_KEY, new AgentToolContext(USER_ID, 11L)));

    @Test
    void rejectsEmptyItems() {
        allowUser();
        var response = tool.forecastDemand(List.of(), 30, false, context);
        assertThat(response).containsEntry("status", "PARAM_ERROR");
        assertThat((String) response.get("message")).contains("forecastItems 不能为空");
        verify(results, never()).submitAndWait(anyLong(), any());
    }

    @Test
    void rejectsTooManyItems() {
        allowUser();
        var items = new ArrayList<ForecastItemInput>();
        for (int index = 0; index < 13; index++) {
            items.add(new ForecastItemInput(String.valueOf(1000 + index), "ALL", null, "HOLT"));
        }
        var response = tool.forecastDemand(items, 30, false, context);
        assertThat(response).containsEntry("status", "PARAM_ERROR");
        assertThat((String) response.get("message")).contains("单次最多 12 个预测项");
    }

    @Test
    void rejectsUnknownMethodWithAvailableCodes() {
        allowUser();
        var response = tool.forecastDemand(List.of(
                new ForecastItemInput("1001", "ALL", null, "NAIVE")), 30, false, context);
        assertThat(response).containsEntry("status", "PARAM_ERROR");
        assertThat((String) response.get("message")).contains("NAIVE").contains("MOVING_AVERAGE");
    }

    @Test
    void rejectsWarehouseScopeMismatch() {
        allowUser();
        var idsForAll = tool.forecastDemand(List.of(
                new ForecastItemInput("1001", "ALL", "201", "HOLT")), 30, false, context);
        assertThat(idsForAll).containsEntry("status", "PARAM_ERROR");
        var missingForSpecific = tool.forecastDemand(List.of(
                new ForecastItemInput("1001", "SPECIFIC", null, "HOLT")), 30, false, context);
        assertThat(missingForSpecific).containsEntry("status", "PARAM_ERROR");
    }

    @Test
    void rejectsOutOfRangePeriods() {
        allowUser();
        var response = tool.forecastDemand(List.of(
                new ForecastItemInput("1001", "ALL", null, "HOLT")), 91, false, context);
        assertThat(response).containsEntry("status", "PARAM_ERROR");
        assertThat((String) response.get("message")).contains("1 到 90");
    }

    @Test
    void returnsServiceFailedWhenPermissionLookupFails() {
        when(users.findByUserId(USER_ID)).thenThrow(new IllegalStateException("数据库不可用"));
        var response = tool.forecastDemand(List.of(
                new ForecastItemInput("1001", "ALL", null, "HOLT")), 30, false, context);
        assertThat(response).containsEntry("status", "SERVICE_FAILED");
        verify(results, never()).submitAndWait(anyLong(), any());
    }

    @Test
    void deniesUserWithoutPredictionDataScope() {
        var user = new LoginUser();
        user.setUserId(USER_ID);
        user.setPermissionCodes(List.of("ai:assistant:use", "product:query"));
        when(users.findByUserId(USER_ID)).thenReturn(user);
        var response = tool.forecastDemand(List.of(
                new ForecastItemInput("1001", "ALL", null, "HOLT")), 30, false, context);
        assertThat(response).containsEntry("status", "PERMISSION_DENIED");
        verify(results, never()).submitAndWait(anyLong(), any());
    }

    @Test
    void allowsUserWithWorkbenchProductAndWarehousePermissions() {
        var user = new LoginUser();
        user.setUserId(USER_ID);
        user.setPermissionCodes(List.of("dashboard:overview:query", "product:query", "warehouse:query"));
        when(users.findByUserId(USER_ID)).thenReturn(user);
        when(results.submitAndWait(eq(USER_ID), any())).thenReturn(
                CompletableFuture.completedFuture(new ForecastResultAssembler.Response(
                        "COMPLETED", LocalDate.of(2026, 12, 8), List.of())));

        var response = tool.forecastDemand(List.of(
                new ForecastItemInput("1001", "ALL", null, "HOLT")), 30, false, context);

        assertThat(response).containsEntry("status", "COMPLETED");
    }

    @Test
    void allowsAiAnalystWithProductWarehouseAndSalesPermissions() {
        var user = new LoginUser();
        user.setUserId(USER_ID);
        user.setPermissionCodes(List.of("product:query", "warehouse:query", "sales:query"));
        when(users.findByUserId(USER_ID)).thenReturn(user);
        when(results.submitAndWait(eq(USER_ID), any())).thenReturn(
                CompletableFuture.completedFuture(new ForecastResultAssembler.Response(
                        "COMPLETED", LocalDate.of(2026, 12, 8), List.of())));

        var response = tool.forecastDemand(List.of(
                new ForecastItemInput("1001", "ALL", null, "HOLT")), 30, false, context);

        assertThat(response).containsEntry("status", "COMPLETED");
    }

    @Test
    void mapsCompletedResultAndInterval() {
        allowUser();
        var entry = new ForecastResultAssembler.Entry("1001", "商品 A", "ALL", null, "全部仓库", null,
                "瓶", "HOLT", "COMPLETED", List.of(),
                List.of(new ForecastModels.Point(LocalDate.of(2026, 12, 9), new BigDecimal("12.35"),
                                new BigDecimal("8.10"), new BigDecimal("16.60")),
                        new ForecastModels.Point(LocalDate.of(2026, 12, 10), new BigDecimal("12.48"),
                                null, null)),
                new ForecastAlgorithmResult.Backtest("COMPLETED", 30, 3, new BigDecimal("3.42"),
                        new BigDecimal("-0.61"), List.of(new BigDecimal("3.1")), null),
                "历史无出库按零统计");
        when(results.submitAndWait(eq(USER_ID), any())).thenReturn(
                CompletableFuture.completedFuture(new ForecastResultAssembler.Response(
                        "COMPLETED", LocalDate.of(2026, 12, 8), List.of(entry))));

        var response = tool.forecastDemand(List.of(
                new ForecastItemInput("1001", "ALL", null, "HOLT")), 30, false, context);

        assertThat(response).containsEntry("status", "COMPLETED");
        assertThat(response.get("dataCutoff")).isEqualTo("2026-12-08");
        var item = firstResult(response);
        assertThat(item).containsEntry("method", "HOLT").containsEntry("unitName", "瓶");
        assertThat(item.get("note")).isEqualTo("历史无出库按零统计");
        var points = (List<Map<String, Object>>) item.get("forecast");
        assertThat(points.get(0)).containsEntry("quantity", new BigDecimal("12.35"))
                .containsEntry("lower", new BigDecimal("8.10"))
                .containsEntry("upper", new BigDecimal("16.60"));
        assertThat(points.get(1).get("lower")).isNull();
        assertThat(points.get(1).get("upper")).isNull();
        var backtest = (Map<String, Object>) item.get("backtest");
        assertThat(backtest).containsEntry("mae", new BigDecimal("3.42"))
                .containsEntry("sampleCount", 3);
        assertThat(backtest).doesNotContainKey("residualStd");
    }

    @Test
    void keepsSuccessfulItemsWhenOverallStatusIsPartial() {
        allowUser();
        var completed = new ForecastResultAssembler.Entry("1001", "商品 A", "ALL", null, "全部仓库", null,
                "瓶", "HOLT", "COMPLETED", List.of(),
                List.of(new ForecastModels.Point(LocalDate.of(2026, 12, 9), new BigDecimal("12.35"),
                        null, null)),
                null, null);
        var insufficient = new ForecastResultAssembler.Entry("1001", "商品 A", "ALL", null, "全部仓库", null,
                "瓶", "CROSTON", "INSUFFICIENT_DATA", List.of(), List.of(), null,
                "该算法所需历史范围内没有销售出库");
        when(results.submitAndWait(eq(USER_ID), any())).thenReturn(
                CompletableFuture.completedFuture(new ForecastResultAssembler.Response(
                        "PARTIAL", LocalDate.of(2026, 12, 8), List.of(completed, insufficient))));

        var response = tool.forecastDemand(List.of(
                new ForecastItemInput("1001", "ALL", null, "HOLT"),
                new ForecastItemInput("1001", "ALL", null, "CROSTON")), 30, false, context);

        assertThat(response).containsEntry("status", "PARTIAL");
        var items = (List<Map<String, Object>>) response.get("results");
        assertThat(items).hasSize(2);
        assertThat(items.get(0)).containsEntry("status", "COMPLETED");
        assertThat(items.get(1)).containsEntry("status", "INSUFFICIENT_DATA");
        assertThat((String) items.get(1).get("note")).contains("没有销售出库");
    }

    @Test
    void returnsBusyWhenServiceRejects() {
        allowUser();
        when(results.submitAndWait(eq(USER_ID), any())).thenThrow(new ForecastRetryableException("繁忙"));
        var response = tool.forecastDemand(List.of(
                new ForecastItemInput("1001", "ALL", null, "HOLT")), 30, false, context);
        assertThat(response).containsEntry("status", "BUSY");
    }

    @Test
    void returnsParamErrorWhenServiceRejectsArguments() {
        allowUser();
        when(results.submitAndWait(eq(USER_ID), any())).thenThrow(new IllegalArgumentException("预测对象或算法不能重复"));
        var response = tool.forecastDemand(List.of(
                new ForecastItemInput("1001", "ALL", null, "HOLT")), 30, false, context);
        assertThat(response).containsEntry("status", "PARAM_ERROR");
        assertThat((String) response.get("message")).contains("预测对象或算法不能重复");
    }

    @Test
    void addsTopLevelMessageForOverallFailure() {
        allowUser();
        var failed = new ForecastResultAssembler.Entry("1001", "商品 A", "ALL", null, "全部仓库", null,
                "瓶", "HOLT", "FAILED", List.of(), List.of(), null, "计算失败");
        when(results.submitAndWait(eq(USER_ID), any())).thenReturn(
                CompletableFuture.completedFuture(new ForecastResultAssembler.Response(
                        "FAILED", LocalDate.of(2026, 12, 8), List.of(failed))));

        var response = tool.forecastDemand(List.of(
                new ForecastItemInput("1001", "ALL", null, "HOLT")), 30, false, context);

        assertThat(response).containsEntry("status", "FAILED");
        assertThat((String) response.get("message")).contains("不要编造数值");
    }

    @Test
    void addsTopLevelMessageForOverallTimeout() {
        allowUser();
        var timedOut = new ForecastResultAssembler.Entry("1001", "商品 A", "ALL", null, "全部仓库", null,
                "瓶", "HOLT", "TIMEOUT", List.of(), List.of(), null, "本次等待超时");
        when(results.submitAndWait(eq(USER_ID), any())).thenReturn(
                CompletableFuture.completedFuture(new ForecastResultAssembler.Response(
                        "TIMEOUT", LocalDate.of(2026, 12, 8), List.of(timedOut))));

        var response = tool.forecastDemand(List.of(
                new ForecastItemInput("1001", "ALL", null, "HOLT")), 30, false, context);

        assertThat(response).containsEntry("status", "TIMEOUT");
        assertThat((String) response.get("message")).contains("稍后重试");
    }

    @Test
    void mapsInvalidProductIdToParamError() {
        allowUser();
        when(results.submitAndWait(eq(USER_ID), any())).thenThrow(
                new BizException(ErrorCode.PARAM_ERROR.getCode(), "productId格式错误，必须为数字字符串"));
        var response = tool.forecastDemand(List.of(
                new ForecastItemInput("abc", "ALL", null, "HOLT")), 30, false, context);
        assertThat(response).containsEntry("status", "PARAM_ERROR");
        assertThat((String) response.get("message")).contains("productId格式错误");
    }

    @Test
    void timeoutCancelsWaiterWithoutCancellingSharedTask() {
        allowUser();
        var waiting = new CompletableFuture<ForecastResultAssembler.Response>();
        when(results.submitAndWait(eq(USER_ID), any())).thenReturn(waiting);
        ReflectionTestUtils.setField(tool, "timeoutSeconds", 0L);

        var response = tool.forecastDemand(List.of(
                new ForecastItemInput("1001", "ALL", null, "HOLT")), 30, false, context);

        assertThat(response).containsEntry("status", "WAIT_TIMEOUT");
        assertThat(waiting).isCancelled();
    }

    @Test
    void returnsServiceFailedWhenFutureFails() {
        allowUser();
        var waiting = new CompletableFuture<ForecastResultAssembler.Response>();
        waiting.completeExceptionally(new IllegalStateException("数据库不可用"));
        when(results.submitAndWait(eq(USER_ID), any())).thenReturn(waiting);

        var response = tool.forecastDemand(List.of(
                new ForecastItemInput("1001", "ALL", null, "HOLT")), 30, false, context);

        assertThat(response).containsEntry("status", "SERVICE_FAILED");
        assertThat((String) response.get("message")).doesNotContain("数据库不可用");
    }

    @Test
    void restoresInterruptFlag() {
        allowUser();
        when(results.submitAndWait(eq(USER_ID), any())).thenReturn(new CompletableFuture<>());
        Thread.currentThread().interrupt();
        try {
            var response = tool.forecastDemand(List.of(
                    new ForecastItemInput("1001", "ALL", null, "HOLT")), 30, false, context);
            assertThat(response).containsEntry("status", "INTERRUPTED");
            assertThat(Thread.interrupted()).isTrue();
        } finally {
            Thread.interrupted();
        }
    }

    @Test
    void treatsBlankWarehouseIdAsAbsentForAllScope() {
        allowUser();
        when(results.submitAndWait(eq(USER_ID), any())).thenReturn(
                CompletableFuture.completedFuture(new ForecastResultAssembler.Response(
                        "COMPLETED", LocalDate.of(2026, 12, 8), List.of())));
        tool.forecastDemand(List.of(new ForecastItemInput("1001", "ALL", "  ", "HOLT")),
                30, false, context);

        var request = ArgumentCaptor.forClass(ForecastResultService.Request.class);
        verify(results).submitAndWait(eq(USER_ID), request.capture());
        assertThat(request.getValue().forecastItems().getFirst().warehouseId()).isNull();
    }

    @Test
    void passesDefaultPeriodsAndForceRefresh() {
        allowUser();
        when(results.submitAndWait(eq(USER_ID), any())).thenReturn(
                CompletableFuture.completedFuture(new ForecastResultAssembler.Response(
                        "COMPLETED", LocalDate.of(2026, 12, 8), List.of())));
        tool.forecastDemand(List.of(new ForecastItemInput("1001", "SPECIFIC", "201", "HOLT")),
                null, true, context);

        var request = ArgumentCaptor.forClass(ForecastResultService.Request.class);
        verify(results).submitAndWait(eq(USER_ID), request.capture());
        assertThat(request.getValue().forecastPeriods()).isEqualTo(30);
        assertThat(request.getValue().forceRefresh()).isTrue();
        assertThat(request.getValue().forecastItems().getFirst().warehouseId()).isEqualTo("201");
    }

    private void allowUser() {
        var user = new LoginUser();
        user.setUserId(USER_ID);
        user.setPermissionCodes(List.of("*"));
        when(users.findByUserId(USER_ID)).thenReturn(user);
    }

    private Map<String, Object> firstResult(Map<String, Object> response) {
        return ((List<Map<String, Object>>) response.get("results")).getFirst();
    }
}
