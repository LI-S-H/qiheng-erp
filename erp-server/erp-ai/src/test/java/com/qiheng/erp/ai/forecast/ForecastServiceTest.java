package com.qiheng.erp.ai.forecast;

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
import com.qiheng.erp.ai.forecast.algorithm.ForecastAlgorithmResult;
import com.qiheng.erp.ai.forecast.algorithm.ForecastAlgorithmRunner;
import com.qiheng.erp.ai.mapper.ForecastMapper;
import com.qiheng.erp.ai.python.sandbox.PythonSandboxRuntime;
import com.qiheng.erp.ai.python.sandbox.PythonSandboxSession;
import java.math.BigDecimal;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.List;
import java.util.Map;
import java.util.ArrayList;
import org.junit.jupiter.api.Test;

class ForecastServiceTest {
    private final ForecastMapper mapper = mock(ForecastMapper.class);
    private final ForecastAlgorithmRunner runner = mock(ForecastAlgorithmRunner.class);
    private final PythonSandboxRuntime runtime = mock(PythonSandboxRuntime.class);
    private final ObjectMapper json = new ObjectMapper().registerModule(new JavaTimeModule());
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-03T02:00:00Z"), ZoneId.of("Asia/Shanghai"));
    private final ForecastService service = new ForecastService(mapper, runner, runtime, json, clock);

    @Test
    void preparedSnapshotKeepsHistoryWhenSourceChangesBeforeCalculation() throws Exception {
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "商品甲", "件")));
        var rows = new ArrayList<ForecastMapper.HistoryRow>();
        rows.add(new ForecastMapper.HistoryRow(101L, 201L, LocalDate.of(2026, 12, 2), "件", 0, 1000L));
        when(mapper.history(any(), any(), any(), any())).thenAnswer(ignored -> List.copyOf(rows));
        when(runtime.openSession(anyString())).thenReturn(mock(PythonSandboxSession.class));
        when(runner.run(any(), any(), anyString(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(
                new ForecastAlgorithmResult("COMPLETED", "MOVING_AVERAGE", "forecast-v1", Map.of(), List.of(BigDecimal.TEN),
                        new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", 1, 0, null, null, "历史不足"), List.of()));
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
    void validatesWarehouseScopeAndHorizon() {
        var invalid = new ForecastModels.Request(List.of(new ForecastModels.ObjectRequest("101", "ALL", "201")), "MOVING_AVERAGE", 3);
        assertThatThrownBy(() -> service.forecast(7L, invalid)).isInstanceOf(IllegalArgumentException.class);
        var invalidDays = new ForecastModels.Request(List.of(new ForecastModels.ObjectRequest("101", "ALL", null)), "MOVING_AVERAGE", 91);
        assertThatThrownBy(() -> service.forecast(7L, invalidDays)).isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void emptyHistoryReportsInsufficientWithoutStartingSandbox() {
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "商品甲", "件")));
        when(mapper.history(any(), any(), any(), any())).thenReturn(List.of());
        var response = service.forecast(7L, new ForecastModels.Request(
                List.of(new ForecastModels.ObjectRequest("101", "ALL", null)), "MOVING_AVERAGE", 3));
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
                        new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", 1, 0, null, null, "历史不足"), List.of()));
        var request = new ForecastModels.Request(List.of(new ForecastModels.ObjectRequest("101", "SPECIFIC", "201"),
                new ForecastModels.ObjectRequest("102", "SPECIFIC", "201")), "MOVING_AVERAGE", 1);
        var response = service.forecast(7L, request);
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
        var response = service.forecast(7L, new ForecastModels.Request(
                List.of(new ForecastModels.ObjectRequest("101", "SPECIFIC", "201")), "MOVING_AVERAGE", 3));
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
        var response = service.forecast(7L, new ForecastModels.Request(
                List.of(new ForecastModels.ObjectRequest("101", "ALL", null)), "MOVING_AVERAGE", 1));
        assertThat(response.objects().getFirst().status()).isEqualTo("FAILED");
        assertThat(response.status()).isEqualTo("FAILED");
        verify(runtime).finishTask(anyString());
    }

    @Test
    void cachesIdenticalInputsPerUserAndRecomputesWhenHistoryChanges() throws Exception {
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "商品甲", "件")));
        var history = new ArrayList<ForecastMapper.HistoryRow>();
        history.add(new ForecastMapper.HistoryRow(101L, 201L, LocalDate.of(2026, 12, 2), "件", 0, 1000L));
        when(mapper.history(any(), any(), any(), any())).thenAnswer(ignored -> List.copyOf(history));
        Map<String, String> cache = new java.util.HashMap<>();
        doAnswer(call -> {
            long user = call.getArgument(0);
            List<ForecastMapper.CacheWrite> rows = call.getArgument(1);
            rows.forEach(row -> cache.put(user + ":" + row.cacheKey(), row.resultJson()));
            return rows.size();
        }).when(mapper).save(anyLong(), any());
        when(mapper.cached(anyLong(), any())).thenAnswer(call -> {
            long user = call.getArgument(0);
            List<String> keys = call.getArgument(1);
            return keys.stream().filter(key -> cache.containsKey(user + ":" + key))
                    .map(key -> new ForecastMapper.CacheRow(key, cache.get(user + ":" + key))).toList();
        });
        when(runtime.openSession(anyString())).thenReturn(mock(PythonSandboxSession.class));
        when(runner.run(any(), any(), anyString(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(
                new ForecastAlgorithmResult("COMPLETED", "MOVING_AVERAGE", "forecast-v1", Map.of(),
                        List.of(new BigDecimal("10")),
                        new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", 1, 0, null, null, "历史不足"), List.of()));
        var request = new ForecastModels.Request(List.of(new ForecastModels.ObjectRequest("101", "ALL", null)), "MOVING_AVERAGE", 1);
        service.forecast(7L, request);
        service.forecast(7L, request);
        verify(runner, times(1)).run(any(), any(), anyString(), org.mockito.ArgumentMatchers.anyInt());
        service.forecast(8L, request);
        history.add(new ForecastMapper.HistoryRow(101L, 201L, LocalDate.of(2026, 12, 1), "件", 0, 500L));
        service.forecast(7L, request);
        verify(runner, times(3)).run(any(), any(), anyString(), org.mockito.ArgumentMatchers.anyInt());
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
                        new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", 1, 0, null, null, "历史不足"), List.of()));
        var response = service.forecast(7L, new ForecastModels.Request(List.of(
                new ForecastModels.ObjectRequest("101", "ALL", null),
                new ForecastModels.ObjectRequest("102", "ALL", null)), "MOVING_AVERAGE", 1));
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
        var response = service.forecast(7L, new ForecastModels.Request(
                List.of(new ForecastModels.ObjectRequest("101", "ALL", null)), "MOVING_AVERAGE", 3));
        assertThat(response.status()).isEqualTo("INSUFFICIENT_DATA");
        assertThat(response.objects().getFirst().limitations()).anyMatch(value -> value.contains("单位不一致"));
        verify(runtime, never()).openSession(anyString());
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
                        new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", 1, 0, null, null, "历史不足"), List.of()));
        var response = service.forecast(7L, new ForecastModels.Request(List.of(
                new ForecastModels.ObjectRequest("101", "SPECIFIC", "201"),
                new ForecastModels.ObjectRequest("101", "SPECIFIC", "202"),
                new ForecastModels.ObjectRequest("101", "ALL", null)), "MOVING_AVERAGE", 1));
        assertThat(response.objects().get(0).history().getFirst().quantity()).isEqualByComparingTo("10");
        assertThat(response.objects().get(1).history().getFirst().quantity()).isEqualByComparingTo("20");
        assertThat(response.objects().get(2).history().getFirst().quantity()).isEqualByComparingTo("30");
        assertThat(response.objects().get(1).limitations()).anyMatch(value -> value.contains("已停用"));
    }
}
