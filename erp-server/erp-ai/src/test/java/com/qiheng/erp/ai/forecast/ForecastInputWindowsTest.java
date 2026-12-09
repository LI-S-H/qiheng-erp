package com.qiheng.erp.ai.forecast;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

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
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ForecastInputWindowsTest {
    private final ForecastMapper mapper = mock(ForecastMapper.class);
    private final ForecastAlgorithmRunner runner = mock(ForecastAlgorithmRunner.class);
    private final PythonSandboxRuntime runtime = mock(PythonSandboxRuntime.class);
    private final Clock clock = Clock.fixed(Instant.parse("2026-12-04T02:00:00Z"), ZoneId.of("Asia/Shanghai"));
    private final ForecastService service = new ForecastService(mapper, runner, runtime,
            new ObjectMapper().registerModule(new JavaTimeModule()), clock);

    @Test
    void newAlgorithmsUseTheirOwnWindowsInMixedBatch() throws Exception {
        var cutoff = LocalDate.of(2026, 12, 3);
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "甲", "件")));
        when(mapper.history(any(), any(), any(), any())).thenReturn(rows(cutoff, 224));
        when(runtime.openSession(anyString())).thenReturn(mock(PythonSandboxSession.class));
        var lengths = new java.util.HashMap<String, Integer>();
        when(runner.run(any(), any(), anyString(), anyInt())).thenAnswer(call -> {
            List<BigDecimal> values = call.getArgument(1);
            String method = call.getArgument(2);
            lengths.put(method, values.size());
            return new ForecastAlgorithmResult("COMPLETED", method, "forecast-v3", Map.of(), List.of(),
                    new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", 30, 0, null, null, null, "历史不足"), List.of());
        });
        service.forecastMany(7L, List.of(new ForecastModels.ObjectRequest("101", "ALL", null)),
                List.of("HOLT_WINTERS", "TSB"), 30);
        verify(mapper).history(any(), eq(cutoff.minusDays(223).atStartOfDay()),
                eq(cutoff.plusDays(1).atStartOfDay()), any());
        assertThat(lengths).containsEntry("HOLT_WINTERS", 164).containsEntry("TSB", 224);
    }

    @Test
    void lightGbmUsesItsOwnWindowAndPassesDates() throws Exception {
        var cutoff = LocalDate.of(2026, 12, 3);
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "甲", "件")));
        when(mapper.history(any(), any(), any(), any())).thenReturn(rows(cutoff, 224));
        when(runtime.openSession(anyString())).thenReturn(mock(PythonSandboxSession.class));
        when(runner.runWithDates(any(), any(), any(), eq("LIGHTGBM"), eq(30), eq(180)))
                .thenReturn(new ForecastAlgorithmResult("COMPLETED", "LIGHTGBM", "forecast-v5", Map.of(),
                        List.of(BigDecimal.ONE),
                        new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", 30, 0, null, null, null, "历史不足"),
                        List.of()));
        var result = service.forecastMany(7L, List.of(new ForecastModels.ObjectRequest("101", "ALL", null)),
                List.of("LIGHTGBM"), 30);
        verify(mapper).history(any(), eq(cutoff.minusDays(223).atStartOfDay()),
                eq(cutoff.plusDays(1).atStartOfDay()), any());
        assertThat(result.objects().getFirst().status()).isEqualTo("COMPLETED");
        verify(runner).runWithDates(any(), any(), any(), eq("LIGHTGBM"), eq(30), eq(180));
    }

    @Test
    void newAlgorithmFingerprintsTrackOnlyTheirOwnInputAndMethod() {
        var cutoff = LocalDate.of(2026, 12, 3);
        var sales = rows(cutoff, 224);
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "甲", "件")));
        when(mapper.history(any(), any(), any(), any())).thenAnswer(call -> {
            LocalDate start = ((LocalDateTime) call.getArgument(1)).toLocalDate();
            return sales.stream().filter(row -> !row.date().isBefore(start)).toList();
        });
        var objects = List.of(new ForecastModels.ObjectRequest("101", "ALL", null));
        String winter = service.fingerprint(service.prepareSnapshot(objects, List.of("HOLT_WINTERS"), 30));
        String tsb = service.fingerprint(service.prepareSnapshot(objects, List.of("TSB"), 30));
        assertThat(winter).isNotNull().isNotEqualTo(tsb);
        sales.set(0, new ForecastMapper.HistoryRow(101L, 201L, cutoff.minusDays(223), "件", 0, 9999L));
        assertThat(service.fingerprint(service.prepareSnapshot(objects, List.of("HOLT_WINTERS"), 30))).isEqualTo(winter);
        assertThat(service.fingerprint(service.prepareSnapshot(objects, List.of("TSB"), 30))).isNotEqualTo(tsb);
    }

    @Test
    void multiMethodQueriesUnionOnceAndSuppliesEachMethodOwnHistory() throws Exception {
        var cutoff = LocalDate.of(2026, 12, 3);
        var rows = rows(cutoff, 224);
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "甲", "件")));
        when(mapper.history(any(), any(), any(), any())).thenReturn(rows);
        when(runtime.openSession(anyString())).thenReturn(mock(PythonSandboxSession.class));
        var lengths = new java.util.HashMap<String, Integer>();
        when(runner.run(any(), any(), anyString(), anyInt())).thenAnswer(call -> {
            List<BigDecimal> values = call.getArgument(1);
            String method = call.getArgument(2);
            lengths.put(method, values.size());
            return new ForecastAlgorithmResult("COMPLETED", method, "forecast-v3", Map.of(), List.of(),
                    new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", 30, 0, null, null, null, "历史不足"), List.of());
        });
        service.forecastMany(7L, List.of(new ForecastModels.ObjectRequest("101", "ALL", null)),
                List.of("MOVING_AVERAGE", "HOLT", "CROSTON"), 30);
        verify(mapper).history(any(), eq(cutoff.minusDays(223).atStartOfDay()),
                eq(cutoff.plusDays(1).atStartOfDay()), any());
        assertThat(lengths).containsEntry("MOVING_AVERAGE", 51).containsEntry("HOLT", 134).containsEntry("CROSTON", 224);
    }

    @Test
    void fingerprintIgnoresOutsideWindowAndDisplayNameButTracksBacktestHistory() {
        var cutoff = LocalDate.of(2026, 12, 3);
        var rows = rows(cutoff, 224);
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "旧名", "件")),
                List.of(new ForecastMapper.ProductRow(101L, "新名", "件")),
                List.of(new ForecastMapper.ProductRow(101L, "新名", "件")));
        when(mapper.history(any(), any(), any(), any())).thenAnswer(call -> {
            LocalDate start = ((LocalDateTime) call.getArgument(1)).toLocalDate();
            return rows.stream().filter(row -> !row.date().isBefore(start)).toList();
        });
        var object = List.of(new ForecastModels.ObjectRequest("101", "ALL", null));
        var baseline = service.fingerprint(service.prepareSnapshot(object, List.of("MOVING_AVERAGE"), 30));
        rows.set(0, new ForecastMapper.HistoryRow(101L, 201L, cutoff.minusDays(223), "件", 0, 9999L));
        assertThat(service.fingerprint(service.prepareSnapshot(object, List.of("MOVING_AVERAGE"), 30))).isEqualTo(baseline);
        rows.set(224 - 20, new ForecastMapper.HistoryRow(101L, 201L, cutoff.minusDays(19), "件", 0, 9999L));
        assertThat(service.fingerprint(service.prepareSnapshot(object, List.of("MOVING_AVERAGE"), 30))).isNotEqualTo(baseline);
    }

    @Test
    void sharesOneHistoryQueryPerObjectAndWarehouseGroup() {
        var cutoff = LocalDate.of(2026, 12, 3);
        when(mapper.products(any())).thenReturn(List.of(
                new ForecastMapper.ProductRow(101L, "甲", "件"),
                new ForecastMapper.ProductRow(102L, "乙", "件")));
        var calls = new ArrayList<String>();
        when(mapper.history(any(), any(), any(), any())).thenAnswer(call -> {
            calls.add(call.getArgument(0) + "/" + call.getArgument(3) + "/"
                    + ((LocalDateTime) call.getArgument(1)).toLocalDate());
            return List.of();
        });
        var items = List.of(
                new ForecastModels.ForecastItem("101", "ALL", null, "HOLT"),
                new ForecastModels.ForecastItem("101", "ALL", null, "MOVING_AVERAGE"),
                new ForecastModels.ForecastItem("101", "SPECIFIC", "201", "HOLT"),
                new ForecastModels.ForecastItem("102", "ALL", null, "MOVING_AVERAGE"));
        var result = service.prepareItemSnapshots(items, 30);
        assertThat(result).hasSize(4);
        // 同商品同仓库范围的不同算法共用一次查询，并取组内最长历史窗口。
        assertThat(calls).containsExactly(
                "101/null/" + cutoff.minusDays(133),
                "101/201/" + cutoff.minusDays(133),
                "102/null/" + cutoff.minusDays(50));
    }

    @Test
    void oldSalesOutsideMethodWindowDoNotBecomeArtificialZeroHistoryInBatch() throws Exception {
        var cutoff = LocalDate.of(2026, 12, 3);
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "甲", "件")));
        when(mapper.history(any(), any(), any(), any())).thenAnswer(call -> {
            LocalDate start = ((LocalDateTime) call.getArgument(1)).toLocalDate();
            var oldSale = new ForecastMapper.HistoryRow(101L, 201L, cutoff.minusDays(100), "件", 0, 1000L);
            return oldSale.date().isBefore(start) ? List.of() : List.of(oldSale);
        });
        when(runtime.openSession(anyString())).thenReturn(mock(PythonSandboxSession.class));
        when(runner.run(any(), any(), anyString(), anyInt())).thenAnswer(call -> {
            String method = call.getArgument(2);
            return new ForecastAlgorithmResult("COMPLETED", method, "forecast-v3", Map.of(), List.of(),
                    new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", 30, 0, null, null, null, "历史不足"), List.of());
        });
        var objects = List.of(new ForecastModels.ObjectRequest("101", "ALL", null));
        var single = service.prepareSnapshot(objects, List.of("MOVING_AVERAGE"), 30);
        assertThat(service.fingerprint(single)).isNull();
        var result = service.forecastMany(7L, objects, List.of("MOVING_AVERAGE", "CROSTON"), 30);
        assertThat(result.objects().getFirst().methods().getFirst().status()).isEqualTo("INSUFFICIENT_DATA");
        assertThat(result.objects().getFirst().methods().getFirst().limitations())
                .contains("该算法所需历史范围内没有销售出库");
        verify(runner, never()).run(any(), any(), eq("MOVING_AVERAGE"), anyInt());
    }

    @Test
    void preparesOnlyRequestedObjectAndMethodPairsUsingOneQueryPerGroup() {
        when(mapper.products(any())).thenReturn(List.of(
                new ForecastMapper.ProductRow(101L, "甲", "件"),
                new ForecastMapper.ProductRow(102L, "乙", "件")));
        when(mapper.history(any(), any(), any(), any())).thenReturn(List.of());
        var items = List.of(
                new ForecastModels.ForecastItem("101", "ALL", null, "HOLT"),
                new ForecastModels.ForecastItem("102", "ALL", null, "TSB"));
        var result = service.prepareItemSnapshots(items, 30);
        assertThat(result).hasSize(2);
        assertThat(result.get(0).methods()).containsExactly("HOLT");
        assertThat(result.get(1).methods()).containsExactly("TSB");
        assertThat(result).allSatisfy(snapshot -> assertThat(snapshot.inputs()).hasSize(1));
        verify(mapper, org.mockito.Mockito.times(2)).history(any(), any(), any(), any());
    }

    @Test
    void earlierBatchOnlySalesDoNotChangeShortMethodInputOrFingerprint() throws Exception {
        var cutoff = LocalDate.of(2026, 12, 3);
        var sales = List.of(
                new ForecastMapper.HistoryRow(101L, 201L, cutoff.minusDays(100), "件", 0, 1000L),
                new ForecastMapper.HistoryRow(101L, 201L, cutoff.minusDays(20), "件", 0, 300L),
                new ForecastMapper.HistoryRow(101L, 201L, cutoff.minusDays(3), "件", 0, 500L));
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "甲", "件")));
        when(mapper.history(any(), any(), any(), any())).thenAnswer(call -> {
            var start = ((LocalDateTime) call.getArgument(1)).toLocalDate();
            return sales.stream().filter(row -> !row.date().isBefore(start)).toList();
        });
        when(runtime.openSession(anyString())).thenReturn(mock(PythonSandboxSession.class));
        var captured = new ArrayList<List<BigDecimal>>();
        when(runner.run(any(), any(), anyString(), anyInt())).thenAnswer(call -> {
            String method = call.getArgument(2);
            if (method.equals("MOVING_AVERAGE")) {
                captured.add(List.copyOf(call.getArgument(1)));
            }
            return new ForecastAlgorithmResult("COMPLETED", method, "forecast-v3", Map.of(), List.of(),
                    new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", 30, 0, null, null, null, "历史不足"), List.of());
        });
        var objects = List.of(new ForecastModels.ObjectRequest("101", "ALL", null));
        var single = service.prepareSnapshot(objects, List.of("MOVING_AVERAGE"), 30);
        var batch = service.prepareSnapshot(objects, List.of("MOVING_AVERAGE", "CROSTON"), 30);
        var batchMoving = new ForecastService.Snapshot(batch.inputs(), List.of("MOVING_AVERAGE"), batch.horizon(), batch.cutoff());
        assertThat(service.fingerprint(single)).isEqualTo(service.fingerprint(batchMoving));
        service.forecastSnapshot(7L, single);
        service.forecastSnapshot(7L, batch);
        assertThat(captured).hasSize(2);
        assertThat(captured.get(0)).hasSize(21).containsExactlyElementsOf(captured.get(1));
    }

    @Test
    void olderDifferentUnitAffectsOnlyMethodsWhoseWindowContainsIt() throws Exception {
        var cutoff = LocalDate.of(2026, 12, 3);
        var sales = List.of(
                new ForecastMapper.HistoryRow(101L, 201L, cutoff.minusDays(100), "箱", 0, 1000L),
                new ForecastMapper.HistoryRow(101L, 201L, cutoff.minusDays(20), "件", 0, 300L));
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "甲", "件")));
        when(mapper.history(any(), any(), any(), any())).thenAnswer(call -> {
            var start = ((LocalDateTime) call.getArgument(1)).toLocalDate();
            return sales.stream().filter(row -> !row.date().isBefore(start)).toList();
        });
        when(runtime.openSession(anyString())).thenReturn(mock(PythonSandboxSession.class));
        when(runner.run(any(), any(), anyString(), anyInt())).thenAnswer(call -> {
            String method = call.getArgument(2);
            return new ForecastAlgorithmResult("COMPLETED", method, "forecast-v3", Map.of(), List.of(),
                    new ForecastAlgorithmResult.Backtest("INSUFFICIENT_DATA", 30, 0, null, null, null, "历史不足"), List.of());
        });
        var objects = List.of(new ForecastModels.ObjectRequest("101", "ALL", null));
        var single = service.prepareSnapshot(objects, List.of("MOVING_AVERAGE"), 30);
        var batch = service.prepareSnapshot(objects, List.of("MOVING_AVERAGE", "CROSTON"), 30);
        var batchMoving = new ForecastService.Snapshot(batch.inputs(), List.of("MOVING_AVERAGE"), batch.horizon(), batch.cutoff());
        assertThat(service.fingerprint(single)).isNotNull().isEqualTo(service.fingerprint(batchMoving));
        var methods = service.forecastSnapshot(7L, batch).objects().getFirst().methods();
        assertThat(methods).extracting(ForecastModels.MethodResult::status).containsExactly("COMPLETED", "INSUFFICIENT_DATA");
        assertThat(methods.get(1).limitations()).contains("历史出库单位不一致，无法直接合并");
        verify(runner, never()).run(any(), any(), eq("CROSTON"), anyInt());
    }

    @Test
    void refreshesNamesAndStatusWithoutRewritingHistoricalUnitsOrPoints() {
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "新名", "箱")));
        when(mapper.warehouses(any())).thenReturn(List.of(new ForecastMapper.WarehouseRow(201L, "新仓", 0)));
        var history = List.of(new ForecastModels.Point(LocalDate.of(2026, 12, 3), BigDecimal.TEN));
        var object = new ForecastModels.ChartObject("101", "旧名", "SPECIFIC", "201", "旧仓", 1,
                "件", "COMPLETED", history, List.of(), null, null);
        var updated = service.refreshChartMetadata(new ForecastModels.ChartResponse("COMPLETED", LocalDate.of(2026, 12, 3), List.of(object)))
                .objects().getFirst();
        assertThat(updated.productName()).isEqualTo("新名");
        assertThat(updated.warehouseName()).isEqualTo("新仓");
        assertThat(updated.warehouseStatus()).isZero();
        assertThat(updated.unitName()).isEqualTo("件");
        assertThat(updated.history()).isEqualTo(history);
    }

    private List<ForecastMapper.HistoryRow> rows(LocalDate cutoff, int days) {
        var rows = new ArrayList<ForecastMapper.HistoryRow>();
        for (int offset = days - 1; offset >= 0; offset--) {
            rows.add(new ForecastMapper.HistoryRow(101L, 201L, cutoff.minusDays(offset), "件", 0, 1000L));
        }
        return rows;
    }
}
