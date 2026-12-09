package com.qiheng.erp.ai.forecast;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.*;

import java.time.LocalDateTime;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.math.BigDecimal;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.Test;
import org.springframework.dao.DuplicateKeyException;

class ForecastTaskServiceTest {
    @Test
    void fullRequestReusesOnlyCompletedTaskWithFullResult() {
        var mapper = mock(ForecastTaskMapper.class);
        var forecast = mock(ForecastService.class);
        var service = new ForecastTaskService(mapper, forecast, new com.fasterxml.jackson.databind.ObjectMapper());
        var snapshot = mock(ForecastService.Snapshot.class);
        var items = List.of(new ForecastModels.ForecastItem("1", "ALL", null, "HOLT"));
        when(forecast.prepareItemSnapshots(items, 30)).thenReturn(List.of(snapshot));
        when(forecast.fingerprint(snapshot)).thenReturn("fingerprint");
        when(mapper.latestFull("fingerprint")).thenReturn(new ForecastTaskMapper.TaskRow("102", "fingerprint", "1", "ALL", null, "COMPLETED", "{}", null, LocalDateTime.now()));
        assertThat(service.submitItemsFull(7L, items, 30).tasks().getFirst().taskId()).isEqualTo("102");
        verify(mapper, never()).latest(any());
        service.shutdown();
    }
    @Test
    void batchOwnedTaskStartsOnlyAfterTransactionCommit() {
        var mapper = mock(ForecastTaskMapper.class);
        var forecast = mock(ForecastService.class);
        var service = new ForecastTaskService(mapper, forecast, new com.fasterxml.jackson.databind.ObjectMapper());
        var snapshot = mock(ForecastService.Snapshot.class);
        var items = List.of(new ForecastModels.ForecastItem("1", "ALL", null, "HOLT"));
        when(forecast.prepareItemSnapshots(items, 30)).thenReturn(List.of(snapshot));
        when(forecast.fingerprint(snapshot)).thenReturn("fingerprint");
        when(mapper.find(any())).thenAnswer(call -> new ForecastTaskMapper.TaskRow(call.getArgument(0), "fingerprint",
                "1", "ALL", null, "PENDING", null, null, LocalDateTime.now().plusMinutes(1)));
        org.springframework.transaction.support.TransactionSynchronizationManager.initSynchronization();
        try {
            service.submitItems(7L, items, 30, false);
            verify(mapper, never()).start(any());
            org.springframework.transaction.support.TransactionSynchronizationManager.getSynchronizations()
                    .forEach(org.springframework.transaction.support.TransactionSynchronization::afterCommit);
            verify(mapper, timeout(3000)).start(any());
        } finally {
            org.springframework.transaction.support.TransactionSynchronizationManager.clearSynchronization();
            service.shutdown();
        }
    }
    @Test
    void batchItemsReuseExistingTasksInRequestedOrder() {
        var mapper = mock(ForecastTaskMapper.class);
        var forecast = mock(ForecastService.class);
        var service = new ForecastTaskService(mapper, forecast, new com.fasterxml.jackson.databind.ObjectMapper());
        var first = mock(ForecastService.Snapshot.class);
        var second = mock(ForecastService.Snapshot.class);
        var items = List.of(new ForecastModels.ForecastItem("1", "ALL", null, "HOLT"),
                new ForecastModels.ForecastItem("1", "ALL", null, "TSB"));
        when(forecast.prepareItemSnapshots(items, 30)).thenReturn(List.of(first, second));
        when(forecast.fingerprint(first)).thenReturn("a");
        when(forecast.fingerprint(second)).thenReturn("b");
        when(mapper.findActive("a")).thenReturn("101");
        when(mapper.findActive("b")).thenReturn("102");
        var result = service.submitItems(7L, items, 30, false);
        assertThat(result.tasks()).extracting(ForecastModels.TaskReference::taskId).containsExactly("101", "102");
        verify(mapper, never()).insert(any(), any(), any(), any(), any(), any(), anyInt(), anyLong());
        service.shutdown();
    }
    @Test
    void cancelsWhenPollingAlreadyMarkedTaskTimeout() {
        var mapper = mock(ForecastTaskMapper.class);
        var runtime = mock(com.qiheng.erp.ai.python.sandbox.PythonSandboxRuntime.class);
        var service = new ForecastTaskService(mapper, mock(ForecastService.class), new com.fasterxml.jackson.databind.ObjectMapper(), runtime);
        when(mapper.expireTask("10001")).thenReturn(0);
        when(mapper.find("10001")).thenReturn(new ForecastTaskMapper.TaskRow("10001", "fingerprint", "1", "ALL",
                null, "TIMEOUT", null, null, LocalDateTime.now()));
        service.expireOwnedTask("10001");
        verify(runtime, timeout(3000)).cancelTask("10001");
        service.shutdown();
    }

    @Test
    void doesNotCancelExecutionWhenDatabaseCannotConfirmExpiration() {
        var mapper = mock(ForecastTaskMapper.class);
        var runtime = mock(com.qiheng.erp.ai.python.sandbox.PythonSandboxRuntime.class);
        var service = new ForecastTaskService(mapper, mock(ForecastService.class), new com.fasterxml.jackson.databind.ObjectMapper(), runtime);
        when(mapper.expireTask("10001")).thenThrow(new IllegalStateException("database unavailable"));
        service.expireOwnedTask("10001");
        verify(runtime, never()).cancelTask(any());
        service.shutdown();
    }

    @Test
    void cancelsOwnedExecutionOnlyAfterDatabaseConfirmsExpiration() {
        var mapper = mock(ForecastTaskMapper.class);
        var runtime = mock(com.qiheng.erp.ai.python.sandbox.PythonSandboxRuntime.class);
        var service = new ForecastTaskService(mapper, mock(ForecastService.class), new com.fasterxml.jackson.databind.ObjectMapper(), runtime);
        when(mapper.expireTask("10001")).thenReturn(1);
        service.expireOwnedTask("10001");
        verify(runtime, timeout(3000)).cancelTask("10001");
        service.shutdown();
    }
    @Test
    void completedTaskPersistsBacktestInChartResult() throws Exception {
        var mapper = mock(ForecastTaskMapper.class);
        var forecast = mock(ForecastService.class);
        var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        var service = new ForecastTaskService(mapper, forecast, json);
        var object = new ForecastModels.ObjectRequest("1", "ALL", null);
        var snapshot = mock(ForecastService.Snapshot.class);
        when(forecast.prepareItemSnapshots(any(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(List.of(snapshot));
        when(forecast.fingerprint(snapshot)).thenReturn("fingerprint");
        when(mapper.find(any())).thenAnswer(call -> new ForecastTaskMapper.TaskRow(call.getArgument(0), "fingerprint",
                "1", "ALL", null, "PENDING", null, null, LocalDateTime.now().plusMinutes(1)));
        when(mapper.start(any())).thenReturn(1);
        var backtest = new com.qiheng.erp.ai.forecast.algorithm.ForecastAlgorithmResult.Backtest(
                "COMPLETED", 1, 3, new BigDecimal("1.20"), BigDecimal.ZERO, null, null);
        var method = new ForecastModels.MethodResult("HOLT_WINTERS", "COMPLETED", "forecast-v3", Map.of(),
                List.of(new ForecastModels.Point(LocalDate.of(2026, 12, 4), BigDecimal.TEN)), backtest,
                List.of("负数预测截断为零"), OffsetDateTime.now());
        var oldHistory = new ForecastModels.Point(LocalDate.of(2026, 9, 1), BigDecimal.ONE);
        var obj = new ForecastModels.ObjectResult("1", "商品", "ALL", null, "全部仓库", null, "件",
                "COMPLETED", List.of(oldHistory), List.of(method), List.of());
        when(forecast.forecastSnapshot(anyLong(), any(), any()))
                .thenReturn(new ForecastModels.Response("COMPLETED", LocalDate.of(2026, 12, 3), OffsetDateTime.now(), List.of(obj)));
        service.submit(1L, new ForecastModels.TaskRequest(List.of(object), "HOLT_WINTERS", 1, true));
        var captured = org.mockito.ArgumentCaptor.forClass(String.class);
        var full = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(mapper, timeout(3000)).finishWithFull(any(), org.mockito.ArgumentMatchers.eq("COMPLETED"), captured.capture(), full.capture());
        assertThat(json.readTree(captured.getValue()).path("objects").get(0).path("backtest").path("sampleCount").asInt()).isEqualTo(3);
        assertThat(json.readTree(captured.getValue()).path("objects").get(0).path("reason").asText())
                .contains("负数预测截断为零");
        assertThat(json.readTree(captured.getValue()).path("objects").get(0).path("history")).isEmpty();
        assertThat(json.readValue(full.getValue(), ForecastModels.Response.class).objects().getFirst().history())
                .containsExactly(oldHistory);
        service.shutdown();
    }
    @Test
    void failedTaskReturnsErrorFromResultJson() {
        var mapper = mock(ForecastTaskMapper.class);
        var service = new ForecastTaskService(mapper, mock(ForecastService.class), new com.fasterxml.jackson.databind.ObjectMapper());
        var row = new ForecastTaskMapper.TaskRow("10001", "fingerprint", "1", "ALL", null, "FAILED",
                "{\"error\":{\"code\":\"BUSY\",\"message\":\"预测任务过多\"}}", null, LocalDateTime.now());
        when(mapper.find("10001")).thenReturn(row);
        var status = service.status("10001");
        assertThat(status.status()).isEqualTo("FAILED");
        assertThat(status.message()).isEqualTo("预测任务过多");
        assertThat(status.result()).isNull();
        service.shutdown();
    }
    @Test
    void registrationUsesNumericSnowflakeIdAndCarriesAlgorithmIdentity() {
        var mapper = mock(ForecastTaskMapper.class);
        var service = new ForecastTaskService(mapper, mock(ForecastService.class), new com.fasterxml.jackson.databind.ObjectMapper());
        var registration = service.register("fingerprint", "1", "ALL", null, "HOLT", 30, false);
        assertThat(registration.taskId()).matches("[0-9]+");
        verify(mapper).insert(any(), org.mockito.ArgumentMatchers.eq("fingerprint"),
                org.mockito.ArgumentMatchers.eq("1"), org.mockito.ArgumentMatchers.eq("ALL"),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq("HOLT"),
                org.mockito.ArgumentMatchers.eq(30), anyLong());
        service.shutdown();
    }

    @Test
    void duplicateRegistrationChecksActiveTwiceAndDoesNotReturnFailedHistory() {
        var mapper = mock(ForecastTaskMapper.class);
        var service = new ForecastTaskService(mapper, mock(ForecastService.class), new com.fasterxml.jackson.databind.ObjectMapper());
        when(mapper.insert(any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), anyLong()))
                .thenThrow(new DuplicateKeyException("active"));
        when(mapper.findActiveCurrent("fingerprint")).thenReturn(null, "10001");
        var registration = service.register("fingerprint", "1", "ALL", null, "HOLT", 30, false);
        assertThat(registration.taskId()).isEqualTo("10001");
        assertThat(registration.owner()).isFalse();
        verify(mapper, times(2)).findActiveCurrent("fingerprint");
        verify(mapper, never()).latest(any());
        service.shutdown();
    }

    @Test
    void concurrentRegistrationReturnsPublishedTaskId() {
        var mapper = mock(ForecastTaskMapper.class);
        var service = new ForecastTaskService(mapper, mock(ForecastService.class), mock(com.fasterxml.jackson.databind.ObjectMapper.class));
        when(mapper.insert(any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), anyLong())).thenThrow(new DuplicateKeyException("active"));
        when(mapper.findActiveCurrent("fingerprint")).thenReturn("existing-task");
        assertThat(service.register("fingerprint", "1", "ALL", null, "HOLT", 30, false).taskId()).isEqualTo("existing-task");
    }

    @Test
    void doesNotFabricateTaskWhenActiveDisappearsAndNoSuccessfulResultExists() {
        var mapper = mock(ForecastTaskMapper.class);
        var service = new ForecastTaskService(mapper, mock(ForecastService.class), mock(com.fasterxml.jackson.databind.ObjectMapper.class));
        when(mapper.insert(any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), anyLong())).thenThrow(new DuplicateKeyException("active"));
        var registration = service.register("fingerprint", "1", "ALL", null, "HOLT", 30, false);
        assertThat(registration.taskId()).isNull();
        assertThat(registration.owner()).isFalse();
        // 普通请求可以在冲突后复用最新成功结果，但没有成功结果时不得编造任务 ID。
        verify(mapper).latest("fingerprint");
    }

    @Test
    void forceRefreshDoesNotReuseEarlierSuccessAfterActiveConflict() {
        var mapper = mock(ForecastTaskMapper.class);
        var service = new ForecastTaskService(mapper, mock(ForecastService.class), mock(com.fasterxml.jackson.databind.ObjectMapper.class));
        when(mapper.insert(any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), anyLong())).thenThrow(new DuplicateKeyException("active"));
        assertThat(service.register("fingerprint", "1", "ALL", null, "HOLT", 30, true).taskId()).isNull();
        verify(mapper, never()).latest(any());
        service.shutdown();
    }

    @Test
    void successfulRegistrationIsTheOnlyOwner() {
        var mapper = mock(ForecastTaskMapper.class);
        var service = new ForecastTaskService(mapper, mock(ForecastService.class), mock(com.fasterxml.jackson.databind.ObjectMapper.class));
        var registration = service.register("fingerprint", "1", "ALL", null, "HOLT", 30, false);
        assertThat(registration.taskId()).isNotBlank();
        assertThat(registration.owner()).isTrue();
        verify(mapper).insert(any(), org.mockito.ArgumentMatchers.eq("fingerprint"),
                org.mockito.ArgumentMatchers.eq("1"), org.mockito.ArgumentMatchers.eq("ALL"),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq("HOLT"),
                org.mockito.ArgumentMatchers.eq(30), anyLong());
    }

    @Test
    void submitFailsWholeRequestWhenRegistrationCannotBeConfirmed() {
        var mapper = mock(ForecastTaskMapper.class);
        var forecast = mock(ForecastService.class);
        var service = new ForecastTaskService(mapper, forecast, new com.fasterxml.jackson.databind.ObjectMapper());
        var snapshot = mock(ForecastService.Snapshot.class);
        var items = List.of(new ForecastModels.ForecastItem("1", "ALL", null, "HOLT"));
        when(forecast.prepareItemSnapshots(items, 30)).thenReturn(List.of(snapshot));
        when(forecast.fingerprint(snapshot)).thenReturn("fingerprint");
        when(mapper.insert(any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), anyLong()))
                .thenThrow(new DuplicateKeyException("active"));
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.submitItems(7L, items, 30, false))
                .isInstanceOf(ForecastRetryableException.class)
                .hasMessage("预测任务状态已变化，请重试");
        verify(mapper, never()).start(any());
        service.shutdown();
    }

    @Test
    void corruptBatchResultMarksOnlyThatItemFailed() throws Exception {
        var mapper = mock(ForecastTaskMapper.class);
        var json = new com.fasterxml.jackson.databind.ObjectMapper().findAndRegisterModules();
        var service = new ForecastTaskService(mapper, mock(ForecastService.class), json);
        when(mapper.findMany(List.of("101", "102"))).thenReturn(List.of(
                new ForecastTaskMapper.BatchTaskRow("101", "COMPLETED", "{broken", LocalDateTime.now()),
                new ForecastTaskMapper.BatchTaskRow("102", "COMPLETED",
                        "{\"status\":\"COMPLETED\",\"dataCutoff\":\"2026-12-03\",\"objects\":[]}", LocalDateTime.now())));
        var statuses = service.statuses(List.of("101", "102"));
        assertThat(statuses.get("101").status().status()).isEqualTo("FAILED");
        assertThat(statuses.get("101").status().message()).contains("读取失败");
        assertThat(statuses.get("102").status().status()).isEqualTo("COMPLETED");
        service.shutdown();
    }

    @Test
    void rejectsNullObjectInsteadOfThrowingNullPointer() {
        var mapper = mock(ForecastTaskMapper.class);
        var forecast = mock(ForecastService.class);
        var service = new ForecastTaskService(mapper, forecast, new com.fasterxml.jackson.databind.ObjectMapper());
        var request = new ForecastModels.TaskRequest(java.util.Arrays.asList((ForecastModels.ObjectRequest) null), "HOLT", 7, false);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> service.submit(1L, request))
                .isInstanceOf(IllegalArgumentException.class);
        verify(forecast, never()).prepareItemSnapshots(any(), anyInt());
        service.shutdown();
    }

    @Test
    void forceRefreshCreatesNewTaskInsteadOfReusingSuccessfulRound() throws Exception {
        var mapper = mock(ForecastTaskMapper.class);
        var forecast = mock(ForecastService.class);
        var json = mock(com.fasterxml.jackson.databind.ObjectMapper.class);
        var service = new ForecastTaskService(mapper, forecast, json);
        var object = new ForecastModels.ObjectRequest("1", "ALL", null);
        var snapshot = mock(ForecastService.Snapshot.class);
        when(forecast.prepareItemSnapshots(any(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(List.of(snapshot));
        when(forecast.fingerprint(snapshot)).thenReturn("fingerprint");
        var id = new AtomicReference<String>();
        when(mapper.insert(any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), anyLong())).thenAnswer(call -> {
            id.set(call.getArgument(0));
            return 1;
        });
        when(mapper.find(any())).thenAnswer(call -> new ForecastTaskMapper.TaskRow(call.getArgument(0), "fingerprint",
                "1", "ALL", null, "PENDING", null, null, LocalDateTime.now().plusMinutes(1)));
        when(mapper.start(any())).thenReturn(1);
        when(forecast.forecastSnapshot(anyLong(), any(), any()))
                .thenReturn(new ForecastModels.Response("COMPLETED", java.time.LocalDate.now(),
                        java.time.OffsetDateTime.now(), List.of()));
        when(json.writeValueAsString(any())).thenReturn("{}");
        var result = service.submit(1L, new ForecastModels.TaskRequest(List.of(object), "NAIVE", 7, true));
        assertThat(result.tasks().getFirst().taskId()).isEqualTo(id.get());
        verify(mapper, never()).latest(any());
        verify(forecast, timeout(3000)).forecastSnapshot(anyLong(), any(), any());
        service.shutdown();
    }
}
