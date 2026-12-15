package com.qiheng.erp.ai.business.forecast.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.doAnswer;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.qiheng.erp.ai.business.forecast.algorithm.ForecastAlgorithmResult;
import com.qiheng.erp.ai.business.forecast.algorithm.ForecastAlgorithmRunner;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.ForecastMapper;
import com.qiheng.erp.ai.capability.python.PythonSandboxRuntime;
import com.qiheng.erp.ai.capability.python.PythonSandboxSession;
import com.qiheng.erp.common.exception.BizException;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

import com.qiheng.erp.ai.business.forecast.domain.ForecastModels;
class ForecastServiceTest {
    private final ForecastMapper mapper = mock(ForecastMapper.class);
    private final ForecastAlgorithmRunner runner = mock(ForecastAlgorithmRunner.class);
    private final PythonSandboxRuntime runtime = mock(PythonSandboxRuntime.class);
    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-03T02:00:00Z"), ZoneId.of("Asia/Shanghai"));
    private final ForecastService service = new ForecastService(mapper, runner, runtime, json, clock);

    /** 测试便捷入口；生产只通过任务服务准备快照并计算。 */
    private ForecastModels.Response forecast(long userId, String method, int periods, ForecastModels.ObjectRequest... objects) {
        return service.forecastMany(userId, List.of(objects), List.of(method), periods);
    }

    @Test
    void preparedSnapshotKeepsHistoryWhenSourceChangesBeforeCalculation() throws Exception {
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "商品甲", "件")));
        var rows = new ArrayList<ForecastMapper.HistoryRow>();
        rows.add(new ForecastMapper.HistoryRow(101L, 201L, LocalDate.of(2026, 12, 2), "件", 0, 1000L));
        when(mapper.history(any(), any(), any(), any())).thenAnswer(ignored -> List.copyOf(rows));
        when(runtime.openSession(anyString())).thenReturn(mock(PythonSandboxSession.class));
        when(runner.run(any(), any(), anyString(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(
                new ForecastAlgorithmResult("COMPLETED", "MOVING_AVERAGE", "forecast-v1", Map.of(), List.of(BigDecimal.TEN),
                        new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", 1, 0, null, null, null, "历史不足"), List.of()));
        var snapshot = service.prepareSnapshot(List.of(new ForecastModels.ObjectRequest("101", "ALL", null)),
                List.of("MOVING_AVERAGE"), 1);
        rows.clear();
        var result = service.forecastSnapshot(7L, snapshot);
        assertThat(result.objects().getFirst().history().getFirst().quantity()).isEqualByComparingTo("10");
        verify(mapper, times(1)).history(any(), any(), any(), any());
    }

    @Test
    void snapshotFingerprintTracksHistoryMethodAndHorizon() {
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "商品甲", "件")));
        var rows = new ArrayList<ForecastMapper.HistoryRow>();
        rows.add(new ForecastMapper.HistoryRow(101L, 201L, LocalDate.of(2026, 12, 2), "件", 0, 1000L));
        when(mapper.history(any(), any(), any(), any())).thenAnswer(ignored -> List.copyOf(rows));
        var objects = List.of(new ForecastModels.ObjectRequest("101", "ALL", null));
        var first = service.prepareSnapshot(objects, List.of("MOVING_AVERAGE"), 1);
        String key = service.fingerprint(first);
        assertThat(service.fingerprint(service.prepareSnapshot(objects, List.of("MOVING_AVERAGE"), 1))).isEqualTo(key);
        assertThat(service.fingerprint(service.prepareSnapshot(objects, List.of("MOVING_AVERAGE"), 2))).isNotEqualTo(key);
        assertThat(service.fingerprint(service.prepareSnapshot(objects, List.of("HOLT"), 1))).isNotEqualTo(key);
        rows.set(0, new ForecastMapper.HistoryRow(101L, 201L, LocalDate.of(2026, 12, 2), "件", 0, 1100L));
        assertThat(service.fingerprint(service.prepareSnapshot(objects, List.of("MOVING_AVERAGE"), 1))).isNotEqualTo(key);
    }

    @Test
    void snapshotFingerprintIgnoresDisplayedNamesAndWarehouseStatus() {
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "旧名", "件")),
                List.of(new ForecastMapper.ProductRow(101L, "新名", "件")),
                List.of(new ForecastMapper.ProductRow(101L, "旧名", "件")));
        when(mapper.warehouses(any())).thenReturn(List.of(new ForecastMapper.WarehouseRow(201L, "仓库", 1)),
                List.of(new ForecastMapper.WarehouseRow(201L, "仓库", 1)),
                List.of(new ForecastMapper.WarehouseRow(201L, "仓库", 0)));
        when(mapper.history(any(), any(), any(), any())).thenReturn(List.of(
                new ForecastMapper.HistoryRow(101L, 201L, LocalDate.of(2026, 12, 2), "件", 0, 1000L)));
        var objects = List.of(new ForecastModels.ObjectRequest("101", "SPECIFIC", "201"));
        String original = service.fingerprint(service.prepareSnapshot(objects, List.of("MOVING_AVERAGE"), 1));
        assertThat(service.fingerprint(service.prepareSnapshot(objects, List.of("MOVING_AVERAGE"), 1))).isEqualTo(original);
        assertThat(service.fingerprint(service.prepareSnapshot(objects, List.of("MOVING_AVERAGE"), 1))).isEqualTo(original);
    }

    @Test
    void rejectsNonNumericProductIdAsParameterError() {
        assertThatThrownBy(() -> forecast(7L, "MOVING_AVERAGE", 7,
                new ForecastModels.ObjectRequest("abc", "ALL", null)))
                .isInstanceOf(BizException.class)
                .hasMessageContaining("productId");
    }

    @Test
    void validatesWarehouseScopeAndHorizon() {
        assertThatThrownBy(() -> forecast(7L, "MOVING_AVERAGE", 3,
                new ForecastModels.ObjectRequest("101", "ALL", "201"))).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> forecast(7L, "MOVING_AVERAGE", 91,
                new ForecastModels.ObjectRequest("101", "ALL", null))).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void emptyHistoryReportsInsufficientWithoutStartingSandbox() {
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "商品甲", "件")));
        when(mapper.history(any(), any(), any(), any())).thenReturn(List.of());
        var response = forecast(7L, "MOVING_AVERAGE", 3,
                new ForecastModels.ObjectRequest("101", "ALL", null));
        assertThat(response.status()).isEqualTo("INSUFFICIENT_DATA");
        assertThat(response.objects().getFirst().status()).isEqualTo("INSUFFICIENT_DATA");
        verify(runtime, never()).openSession(anyString());
    }

    @Test
    void usesConfirmedHistoryAndReturnsPartialForOtherObject() throws Exception {
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "商品甲", "件"),
                new ForecastMapper.ProductRow(102L, "商品乙", "件")));
        when(mapper.warehouses(any())).thenReturn(List.of(new ForecastMapper.WarehouseRow(201L, "A仓", 1)));
        when(mapper.history(any(), any(), any(), any())).thenReturn(List.of(
                new ForecastMapper.HistoryRow(101L, 201L, LocalDate.of(2026, 12, 1), "件", 0, 1000L),
                new ForecastMapper.HistoryRow(101L, 201L, LocalDate.of(2026, 12, 2), "件", 0, 1200L)));
        var sandbox = mock(PythonSandboxSession.class);
        when(runtime.openSession(anyString())).thenReturn(sandbox);
        when(runner.run(any(), any(), anyString(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(
                new ForecastAlgorithmResult("COMPLETED", "MOVING_AVERAGE", "forecast-v1", Map.of(),
                        List.of(new BigDecimal("12")),
                        new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", 1, 0, null, null, null, "历史不足"), List.of()));
        var response = forecast(7L, "MOVING_AVERAGE", 1,
                new ForecastModels.ObjectRequest("101", "SPECIFIC", "201"),
                new ForecastModels.ObjectRequest("102", "SPECIFIC", "201"));
        assertThat(response.status()).isEqualTo("PARTIAL");
        assertThat(response.objects().getFirst().history()).hasSize(2);
        assertThat(response.objects().getFirst().methods().getFirst().forecast().getFirst().date())
                .isEqualTo(LocalDate.of(2026, 12, 3));
        assertThat(response.objects().get(1).status()).isEqualTo("INSUFFICIENT_DATA");
        verify(runtime).finishTask(anyString());
    }

    @Test
    void missingSpecificWarehouseIsNotReportedAsAllWarehouses() {
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "商品甲", "件")));
        when(mapper.warehouses(any())).thenReturn(List.of());
        when(mapper.history(any(), any(), any(), any())).thenReturn(List.of());
        var response = forecast(7L, "MOVING_AVERAGE", 3,
                new ForecastModels.ObjectRequest("101", "SPECIFIC", "201"));
        assertThat(response.objects().getFirst().status()).isEqualTo("FAILED");
        assertThat(response.status()).isEqualTo("FAILED");
        assertThat(response.objects().getFirst().warehouseName()).isNull();
        assertThat(response.objects().getFirst().limitations()).anyMatch(s -> s.contains("不存在"));
    }

    @Test
    void finishesTaskWhenOpeningSandboxFails() {
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "商品甲", "件")));
        when(mapper.history(any(), any(), any(), any())).thenReturn(List.of(
                new ForecastMapper.HistoryRow(101L, 201L, LocalDate.of(2026, 12, 2), "件", 0, 1000L)));
        when(runtime.openSession(anyString())).thenThrow(new IllegalStateException("不可用"));
        var response = forecast(7L, "MOVING_AVERAGE", 1,
                new ForecastModels.ObjectRequest("101", "ALL", null));
        assertThat(response.objects().getFirst().status()).isEqualTo("FAILED");
        assertThat(response.status()).isEqualTo("FAILED");
        verify(runtime).finishTask(anyString());
    }

    @Test
    void synchronousCalculationDoesNotUseUserScopedCache() throws Exception {
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "商品甲", "件")));
        var history = new ArrayList<ForecastMapper.HistoryRow>();
        history.add(new ForecastMapper.HistoryRow(101L, 201L, LocalDate.of(2026, 12, 2), "件", 0, 1000L));
        when(mapper.history(any(), any(), any(), any())).thenAnswer(ignored -> List.copyOf(history));
        when(runtime.openSession(anyString())).thenReturn(mock(PythonSandboxSession.class));
        when(runner.run(any(), any(), anyString(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(
                new ForecastAlgorithmResult("COMPLETED", "MOVING_AVERAGE", "forecast-v1", Map.of(),
                        List.of(new BigDecimal("10")),
                        new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", 1, 0, null, null, null, "历史不足"), List.of()));
        var object = new ForecastModels.ObjectRequest("101", "ALL", null);
        forecast(7L, "MOVING_AVERAGE", 1, object);
        forecast(7L, "MOVING_AVERAGE", 1, object);
        verify(runner, times(2)).run(any(), any(), anyString(), org.mockito.ArgumentMatchers.anyInt());
        forecast(8L, "MOVING_AVERAGE", 1, object);
        history.add(new ForecastMapper.HistoryRow(101L, 201L, LocalDate.of(2026, 12, 1), "件", 0, 500L));
        forecast(7L, "MOVING_AVERAGE", 1, object);
        verify(runner, times(4)).run(any(), any(), anyString(), org.mockito.ArgumentMatchers.anyInt());
    }

    @Test
    void rebuildsClosedSandboxForFollowingObject() throws Exception {
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "甲", "件"),
                new ForecastMapper.ProductRow(102L, "乙", "件")));
        when(mapper.history(any(), any(), any(), any())).thenReturn(List.of(
                new ForecastMapper.HistoryRow(101L, 201L, LocalDate.of(2026, 12, 2), "件", 0, 1000L),
                new ForecastMapper.HistoryRow(102L, 201L, LocalDate.of(2026, 12, 2), "件", 0, 1200L)));
        var failed = mock(PythonSandboxSession.class);
        var next = mock(PythonSandboxSession.class);
        when(failed.isClosed()).thenReturn(true);
        when(runtime.openSession(anyString())).thenReturn(failed, next);
        when(runner.run(any(), any(), anyString(), org.mockito.ArgumentMatchers.anyInt()))
                .thenThrow(new IllegalStateException("超时"))
                .thenReturn(new ForecastAlgorithmResult("COMPLETED", "MOVING_AVERAGE", "forecast-v1", Map.of(),
                        List.of(new BigDecimal("12")),
                        new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", 1, 0, null, null, null, "历史不足"), List.of()));
        var response = forecast(7L, "MOVING_AVERAGE", 1,
                new ForecastModels.ObjectRequest("101", "ALL", null),
                new ForecastModels.ObjectRequest("102", "ALL", null));
        assertThat(response.status()).isEqualTo("PARTIAL");
        assertThat(response.objects().get(0).status()).isEqualTo("FAILED");
        assertThat(response.objects().get(1).status()).isEqualTo("COMPLETED");
        verify(runtime, times(2)).openSession(anyString());
    }

    @Test
    void refusesToCombineDifferentHistoricalUnits() {
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "甲", "件")));
        when(mapper.history(any(), any(), any(), any())).thenReturn(List.of(
                new ForecastMapper.HistoryRow(101L, 201L, LocalDate.of(2026, 12, 1), "箱", 0, 100L)));
        var response = forecast(7L, "MOVING_AVERAGE", 3,
                new ForecastModels.ObjectRequest("101", "ALL", null));
        assertThat(response.status()).isEqualTo("INSUFFICIENT_DATA");
        assertThat(response.objects().getFirst().limitations()).anyMatch(value -> value.contains("单位不一致"));
        verify(runtime, never()).openSession(anyString());
    }

    @Test
    void warnsWhenRecentDaysHaveNoConfirmedSales() throws Exception {
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "商品甲", "件")));
        when(mapper.history(any(), any(), any(), any())).thenReturn(List.of(
                new ForecastMapper.HistoryRow(101L, 201L, LocalDate.of(2026, 11, 28), "件", 0, 1000L)));
        when(runtime.openSession(anyString())).thenReturn(mock(PythonSandboxSession.class));
        when(runner.run(any(), any(), anyString(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(
                new ForecastAlgorithmResult("COMPLETED", "MOVING_AVERAGE", "forecast-v5", Map.of(),
                        List.of(new BigDecimal("10")),
                        new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", 1, 0, null, null, null, "样本不足"),
                        List.of()));
        var response = forecast(7L, "MOVING_AVERAGE", 1,
                new ForecastModels.ObjectRequest("101", "ALL", null));
        assertThat(response.objects().getFirst().limitations())
                .anyMatch(value -> value.contains("最近 4 天") && value.contains("没有已确认销售出库"));
    }

    @Test
    void addsApproximateIntervalFromBacktestResidualStd() throws Exception {
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "商品甲", "件")));
        when(mapper.history(any(), any(), any(), any())).thenReturn(List.of(
                new ForecastMapper.HistoryRow(101L, 201L, LocalDate.of(2026, 12, 1), "件", 0, 1000L)));
        when(runtime.openSession(anyString())).thenReturn(mock(PythonSandboxSession.class));
        when(runner.run(any(), any(), anyString(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(
                new ForecastAlgorithmResult("COMPLETED", "MOVING_AVERAGE", "forecast-v5", Map.of(),
                        List.of(new BigDecimal("10"), new BigDecimal("20")),
                        new ForecastAlgorithmResult.Backtest("COMPLETED", 2, 3, new BigDecimal("1.5"), BigDecimal.ZERO,
                                List.of(new BigDecimal("1"), new BigDecimal("2")), null), List.of()));
        var response = forecast(7L, "MOVING_AVERAGE", 2,
                new ForecastModels.ObjectRequest("101", "ALL", null));
        var points = response.objects().getFirst().methods().getFirst().forecast();
        assertThat(points.get(0).lower()).isEqualByComparingTo("8.04");
        assertThat(points.get(0).upper()).isEqualByComparingTo("11.96");
        assertThat(points.get(1).lower()).isEqualByComparingTo("16.08");
        assertThat(points.get(1).upper()).isEqualByComparingTo("23.92");
    }

    @Test
    void leavesIntervalEmptyWhenBacktestHasNoResidualStd() throws Exception {
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "商品甲", "件")));
        when(mapper.history(any(), any(), any(), any())).thenReturn(List.of(
                new ForecastMapper.HistoryRow(101L, 201L, LocalDate.of(2026, 12, 1), "件", 0, 1000L)));
        when(runtime.openSession(anyString())).thenReturn(mock(PythonSandboxSession.class));
        when(runner.run(any(), any(), anyString(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(
                new ForecastAlgorithmResult("COMPLETED", "MOVING_AVERAGE", "forecast-v5", Map.of(),
                        List.of(new BigDecimal("10")),
                        new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", 1, 1, null, null, null, "样本不足"),
                        List.of()));
        var response = forecast(7L, "MOVING_AVERAGE", 1,
                new ForecastModels.ObjectRequest("101", "ALL", null));
        var point = response.objects().getFirst().methods().getFirst().forecast().getFirst();
        assertThat(point.quantity()).isEqualByComparingTo("10");
        assertThat(point.lower()).isNull();
        assertThat(point.upper()).isNull();
    }

    @Test
    void specifiedWarehousesHaveSeparateSeriesAndAllCombinesThem() throws Exception {
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "甲", "件")));
        when(mapper.warehouses(any())).thenReturn(List.of(new ForecastMapper.WarehouseRow(201L, "A", 1),
                new ForecastMapper.WarehouseRow(202L, "B", 0)));
        when(mapper.history(any(), any(), any(), any())).thenReturn(List.of(
                new ForecastMapper.HistoryRow(101L, 201L, LocalDate.of(2026, 12, 2), "件", 0, 1000L),
                new ForecastMapper.HistoryRow(101L, 202L, LocalDate.of(2026, 12, 2), "件", 0, 2000L)));
        when(runtime.openSession(anyString())).thenReturn(mock(PythonSandboxSession.class));
        when(runner.run(any(), any(), anyString(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(
                new ForecastAlgorithmResult("COMPLETED", "MOVING_AVERAGE", "forecast-v1", Map.of(),
                        List.of(new BigDecimal("10")),
                        new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", 1, 0, null, null, null, "历史不足"), List.of()));
        var response = forecast(7L, "MOVING_AVERAGE", 1,
                new ForecastModels.ObjectRequest("101", "SPECIFIC", "201"),
                new ForecastModels.ObjectRequest("101", "SPECIFIC", "202"),
                new ForecastModels.ObjectRequest("101", "ALL", null));
        assertThat(response.objects().get(0).history().getFirst().quantity()).isEqualByComparingTo("10");
        assertThat(response.objects().get(1).history().getFirst().quantity()).isEqualByComparingTo("20");
        assertThat(response.objects().get(2).history().getFirst().quantity()).isEqualByComparingTo("30");
        assertThat(response.objects().get(1).limitations()).anyMatch(value -> value.contains("已停用"));
    }
}
