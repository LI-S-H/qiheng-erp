package com.qiheng.erp.ai.business.forecast.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import com.qiheng.erp.ai.business.forecast.domain.ForecastModels;
import com.qiheng.erp.ai.business.forecast.domain.ForecastRetryableException;
class ForecastResultServiceTest {
    private final ForecastTaskService tasks = mock(ForecastTaskService.class);
    private final ForecastResultService service = new ForecastResultService(tasks, false);
    private final LocalDate cutoff = LocalDate.of(2026, 12, 3);

    @Test
    void returnsCompletedItemsInRequestedOrder() {
        var item = new ForecastModels.ForecastItem("1", "ALL", null, "HOLT");
        when(tasks.submitItems(7L, List.of(item), 30, false)).thenReturn(new ForecastModels.TaskSubmission(
                List.of(new ForecastModels.TaskReference("1", "ALL", null, "101")), cutoff));
        var chart = new ForecastModels.ChartResponse("COMPLETED", cutoff, List.of(new ForecastModels.ChartObject(
                "1", "商品", "ALL", null, "全部仓库", null, "件", "COMPLETED",
                List.of(), List.of(new ForecastModels.Point(cutoff.plusDays(1), BigDecimal.TEN)), null, null)));
        when(tasks.statuses(List.of("101"))).thenReturn(Map.of("101", new ForecastTaskService.BatchStatus(
                new ForecastModels.TaskStatus("101", "COMPLETED", chart, null), LocalDateTime.now())));
        var response = service.submitAndWait(7L, new ForecastResultService.Request(List.of(item), 30, false)).join();
        assertThat(response.status()).isEqualTo("COMPLETED");
        assertThat(response.dataCutoff()).isEqualTo(cutoff);
        assertThat(response.forecastResults()).extracting(ForecastResultAssembler.Entry::method)
                .containsExactly("HOLT");
        service.shutdown();
    }

    @Test
    void expiredWaitReturnsCompletedItemsAndMarksRestTimeout() throws Exception {
        var done = new ForecastModels.ForecastItem("1", "ALL", null, "HOLT");
        var running = new ForecastModels.ForecastItem("2", "ALL", null, "TSB");
        when(tasks.submitItems(7L, List.of(done, running), 30, false)).thenReturn(new ForecastModels.TaskSubmission(
                List.of(new ForecastModels.TaskReference("1", "ALL", null, "101"),
                        new ForecastModels.TaskReference("2", "ALL", null, "102")), cutoff));
        var chart = new ForecastModels.ChartResponse("COMPLETED", cutoff, List.of(new ForecastModels.ChartObject(
                "1", "商品", "ALL", null, "全部仓库", null, "件", "COMPLETED", List.of(), List.of(), null, null)));
        when(tasks.statuses(anyList())).thenReturn(Map.of(
                "101", new ForecastTaskService.BatchStatus(new ForecastModels.TaskStatus("101", "COMPLETED", chart, null), null),
                "102", new ForecastTaskService.BatchStatus(new ForecastModels.TaskStatus("102", "RUNNING", null, null), null)));
        var timeout = ForecastResultService.class.getDeclaredField("waiterTimeoutSeconds");
        timeout.setAccessible(true);
        timeout.setLong(service, 0);
        var response = service.submitAndWait(7L, new ForecastResultService.Request(List.of(done, running), 30, false)).join();
        assertThat(response.status()).isEqualTo("PARTIAL");
        assertThat(response.forecastResults()).extracting(ForecastResultAssembler.Entry::productId)
                .containsExactly("1", "2");
        assertThat(response.forecastResults()).extracting(ForecastResultAssembler.Entry::status)
                .containsExactly("COMPLETED", "TIMEOUT");
        assertThat(response.forecastResults().get(1).reason()).isEqualTo("本次等待超时");
        service.shutdown();
    }

    /** 数据库与 JVM 时钟存在偏差时，已完成任务不能因 completed_at 较晚被误判为 TIMEOUT。 */
    @Test
    void completedResultIsNotDowngradedByDatabaseClockSkew() {
        var item = new ForecastModels.ForecastItem("1", "ALL", null, "HOLT");
        when(tasks.submitItems(7L, List.of(item), 30, false)).thenReturn(new ForecastModels.TaskSubmission(
                List.of(new ForecastModels.TaskReference("1", "ALL", null, "101")), cutoff));
        var chart = new ForecastModels.ChartResponse("COMPLETED", cutoff, List.of(new ForecastModels.ChartObject(
                "1", "商品", "ALL", null, "全部仓库", null, "件", "COMPLETED", List.of(), List.of(), null, null)));
        when(tasks.statuses(List.of("101"))).thenReturn(Map.of("101", new ForecastTaskService.BatchStatus(
                new ForecastModels.TaskStatus("101", "COMPLETED", chart, null), LocalDateTime.now().plusHours(2))));
        var response = service.submitAndWait(7L, new ForecastResultService.Request(List.of(item), 30, false)).join();
        assertThat(response.forecastResults().getFirst().status()).isEqualTo("COMPLETED");
        service.shutdown();
    }

    @Test
    void pollsAllWaitersWithOneDatabaseQuery() {
        var first = new ForecastModels.ForecastItem("1", "ALL", null, "HOLT");
        var second = new ForecastModels.ForecastItem("2", "ALL", null, "TSB");
        when(tasks.submitItems(7L, List.of(first), 30, false)).thenReturn(new ForecastModels.TaskSubmission(
                List.of(new ForecastModels.TaskReference("1", "ALL", null, "101")), cutoff));
        when(tasks.submitItems(7L, List.of(second), 30, false)).thenReturn(new ForecastModels.TaskSubmission(
                List.of(new ForecastModels.TaskReference("2", "ALL", null, "102")), cutoff));
        when(tasks.statuses(anyList())).thenReturn(Map.of(
                "101", new ForecastTaskService.BatchStatus(new ForecastModels.TaskStatus("101", "RUNNING", null, null), null),
                "102", new ForecastTaskService.BatchStatus(new ForecastModels.TaskStatus("102", "RUNNING", null, null), null)));
        var firstFuture = service.submitAndWait(7L, new ForecastResultService.Request(List.of(first), 30, false));
        var secondFuture = service.submitAndWait(7L, new ForecastResultService.Request(List.of(second), 30, false));
        assertThat(firstFuture).isNotDone();
        assertThat(secondFuture).isNotDone();
        clearInvocations(tasks);
        service.checkWaiters();
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<String>> ids = ArgumentCaptor.forClass(List.class);
        verify(tasks, times(1)).statuses(ids.capture());
        assertThat(ids.getValue()).containsExactlyInAnyOrder("101", "102");
        service.shutdown();
    }

    @Test
    void releasesReservedSlotWhenSubmitFailsAndWhenWaitCompletes() throws Exception {
        var item = new ForecastModels.ForecastItem("1", "ALL", null, "HOLT");
        var submission = new ForecastModels.TaskSubmission(
                List.of(new ForecastModels.TaskReference("1", "ALL", null, "101")), cutoff);
        when(tasks.submitItems(7L, List.of(item), 30, false))
                .thenThrow(new IllegalStateException("database unavailable"))
                .thenReturn(submission);
        var chart = new ForecastModels.ChartResponse("COMPLETED", cutoff, List.of(new ForecastModels.ChartObject(
                "1", "商品", "ALL", null, "全部仓库", null, "件", "COMPLETED", List.of(), List.of(), null, null)));
        when(tasks.statuses(List.of("101"))).thenReturn(Map.of("101", new ForecastTaskService.BatchStatus(
                new ForecastModels.TaskStatus("101", "COMPLETED", chart, null), null)));
        var limit = ForecastResultService.class.getDeclaredField("waiterLimit");
        limit.setAccessible(true);
        limit.setInt(service, 1);
        var request = new ForecastResultService.Request(List.of(item), 30, false);
        assertThatThrownBy(() -> service.submitAndWait(7L, request)).isInstanceOf(IllegalStateException.class);
        // 失败路径必须释放名额，否则下一次同等请求会被认定超限。
        assertThat(service.submitAndWait(7L, request).join().status()).isEqualTo("COMPLETED");
        var count = ForecastResultService.class.getDeclaredField("waiterCount");
        count.setAccessible(true);
        assertThat(((java.util.concurrent.atomic.AtomicInteger) count.get(service)).get()).isZero();
        service.shutdown();
    }

    @Test
    void rejectsNewWaiterBeforeSubmittingWhenAtLimit() throws Exception {
        var item = new ForecastModels.ForecastItem("1", "ALL", null, "HOLT");
        when(tasks.submitItems(anyLong(), anyList(), anyInt(), anyBoolean())).thenReturn(new ForecastModels.TaskSubmission(
                List.of(new ForecastModels.TaskReference("1", "ALL", null, "101")), cutoff));
        when(tasks.statuses(anyList())).thenReturn(Map.of("101", new ForecastTaskService.BatchStatus(
                new ForecastModels.TaskStatus("101", "RUNNING", null, null), null)));
        var limit = ForecastResultService.class.getDeclaredField("waiterLimit");
        limit.setAccessible(true);
        limit.setInt(service, 1);
        var request = new ForecastResultService.Request(List.of(item), 30, false);
        service.submitAndWait(7L, request);
        assertThatThrownBy(() -> service.submitAndWait(7L, request))
                .isInstanceOf(ForecastRetryableException.class)
                .hasMessageContaining("等待请求过多");
        verify(tasks, times(1)).submitItems(anyLong(), anyList(), anyInt(), anyBoolean());
        service.shutdown();
    }
}
