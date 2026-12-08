package com.qiheng.erp.ai.forecast;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.LocalDate;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.junit.jupiter.api.Test;

class ForecastLegacyServiceTest {
    @Test
    void retriesChartOnlyTaskAndReturnsCompleteResult() throws Exception {
        var results = mock(ForecastResultService.class);
        var taskMapper = mock(ForecastTaskMapper.class);
        var json = new ObjectMapper().findAndRegisterModules();
        var service = new ForecastLegacyService(results, taskMapper, json);
        var cutoff = LocalDate.of(2026, 12, 3);
        var request = new ForecastModels.Request(List.of(new ForecastModels.ObjectRequest("1", "ALL", null)), "HOLT", 7);
        var item = new ForecastModels.ForecastItem("1", "ALL", null, "HOLT");
        var first = new ForecastResultService.Prepared(List.of(new ForecastResultService.Ref(item, "101")), cutoff);
        var second = new ForecastResultService.Prepared(List.of(new ForecastResultService.Ref(item, "102")), cutoff);
        when(results.submitAndWaitFull(7L, List.of(item), 7)).thenReturn(
                new ForecastResultService.Waited(first, CompletableFuture.completedFuture(assembled(cutoff, item))),
                new ForecastResultService.Waited(second, CompletableFuture.completedFuture(assembled(cutoff, item))));
        when(taskMapper.fullResults(List.of("101"))).thenReturn(List.of(new ForecastTaskMapper.FullResultRow("101", null)));
        var complete = new ForecastModels.ObjectResult("1", "name", "ALL", null, null, null, "piece",
                "COMPLETED", List.of(), List.of(), List.of());
        var full = new ForecastModels.Response("COMPLETED", cutoff, null, List.of(complete));
        when(taskMapper.fullResults(List.of("102")))
                .thenReturn(List.of(new ForecastTaskMapper.FullResultRow("102", json.writeValueAsString(full))));
        assertThat(service.forecast(7L, request).join()).isEqualTo(full);
        verify(results, times(2)).submitAndWaitFull(eq(7L), any(), eq(7));
    }

    @Test
    void cancelingOuterWaitCancelsInnerWaiter() {
        var results = mock(ForecastResultService.class);
        var service = new ForecastLegacyService(results, mock(ForecastTaskMapper.class), new ObjectMapper());
        var cutoff = LocalDate.of(2026, 12, 3);
        var request = new ForecastModels.Request(List.of(new ForecastModels.ObjectRequest("1", "ALL", null)), "HOLT", 7);
        var item = new ForecastModels.ForecastItem("1", "ALL", null, "HOLT");
        var prepared = new ForecastResultService.Prepared(List.of(new ForecastResultService.Ref(item, "101")), cutoff);
        var waiting = new CompletableFuture<ForecastResultAssembler.Response>();
        when(results.submitAndWaitFull(7L, List.of(item), 7))
                .thenReturn(new ForecastResultService.Waited(prepared, waiting));
        var outer = service.forecast(7L, request);
        assertThat(outer.cancel(false)).isTrue();
        assertThat(waiting.isCancelled()).isTrue();
    }

    @Test
    void rejectsNullObjectBeforeSubmittingTasks() {
        var results = mock(ForecastResultService.class);
        var service = new ForecastLegacyService(results, mock(ForecastTaskMapper.class), new ObjectMapper());
        var request = new ForecastModels.Request(java.util.Arrays.asList((ForecastModels.ObjectRequest) null), "HOLT", 7);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.forecast(7L, request))
                .isInstanceOf(IllegalArgumentException.class);
        verify(results, never()).submitAndWaitFull(anyLong(), any(), anyInt());
    }

    private ForecastResultAssembler.Response assembled(LocalDate cutoff, ForecastModels.ForecastItem item) {
        var entry = new ForecastResultAssembler.Entry(item.productId(), "name", item.warehouseScope(),
                item.warehouseId(), null, null, "piece", item.method(), "COMPLETED",
                List.of(), List.of(), null, null);
        return new ForecastResultAssembler.Response("COMPLETED", cutoff, List.of(entry));
    }
}