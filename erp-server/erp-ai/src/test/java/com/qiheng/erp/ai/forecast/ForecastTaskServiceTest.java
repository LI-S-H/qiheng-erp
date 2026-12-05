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
    void cancelsOwnedExecutionEvenIfDatabaseExpirationFails() throws Exception {
        var mapper = mock(ForecastTaskMapper.class);
        var runtime = mock(com.qiheng.erp.ai.python.sandbox.PythonSandboxRuntime.class);
        var service = new ForecastTaskService(mapper, mock(ForecastService.class), new com.fasterxml.jackson.databind.ObjectMapper(), runtime);
        when(mapper.expireTask("10001")).thenThrow(new IllegalStateException("database unavailable"));
        service.expireOwnedTask("10001");
        verify(runtime).cancelTask("10001");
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
        when(forecast.prepareSnapshot(any(), any(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(snapshot);
        when(forecast.splitSnapshot(snapshot)).thenReturn(List.of(snapshot));
        when(forecast.fingerprint(snapshot)).thenReturn("fingerprint");
        when(mapper.find(any())).thenAnswer(call -> new ForecastTaskMapper.TaskRow(call.getArgument(0), "fingerprint",
                "1", "ALL", null, "PENDING", null, null, LocalDateTime.now().plusMinutes(1)));
        when(mapper.start(any())).thenReturn(1);
        var backtest = new com.qiheng.erp.ai.forecast.algorithm.ForecastAlgorithmResult.Backtest(
                "COMPLETED", 1, 3, new BigDecimal("1.20"), BigDecimal.ZERO, null);
        var method = new ForecastModels.MethodResult("HOLT_WINTERS", "COMPLETED", "forecast-v3", Map.of(),
                List.of(new ForecastModels.Point(LocalDate.of(2026, 12, 4), BigDecimal.TEN)), backtest,
                List.of("负数预测截断为零"), OffsetDateTime.now());
        var obj = new ForecastModels.ObjectResult("1", "商品", "ALL", null, "全部仓库", null, "件",
                "COMPLETED", List.of(), List.of(method), List.of());
        when(forecast.forecastSnapshot(anyLong(), any(), org.mockito.ArgumentMatchers.eq(false), any()))
                .thenReturn(new ForecastModels.Response("COMPLETED", LocalDate.of(2026, 12, 3), OffsetDateTime.now(), List.of(obj)));
        service.submit(1L, new ForecastModels.TaskRequest(List.of(object), "HOLT_WINTERS", 1, true));
        var captured = org.mockito.ArgumentCaptor.forClass(String.class);
        verify(mapper, timeout(3000)).finish(any(), org.mockito.ArgumentMatchers.eq("COMPLETED"), captured.capture());
        assertThat(json.readTree(captured.getValue()).path("objects").get(0).path("backtest").path("sampleCount").asInt()).isEqualTo(3);
        assertThat(json.readTree(captured.getValue()).path("objects").get(0).path("reason").asText())
                .contains("负数预测截断为零");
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
        var registration = service.register("fingerprint", "1", "ALL", null, "HOLT", 30);
        assertThat(registration.taskId()).matches("[0-9]+");
        verify(mapper).insert(any(), org.mockito.ArgumentMatchers.eq("fingerprint"),
                org.mockito.ArgumentMatchers.eq("1"), org.mockito.ArgumentMatchers.eq("ALL"),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq("HOLT"),
                org.mockito.ArgumentMatchers.eq(30), any(LocalDateTime.class));
        service.shutdown();
    }

    @Test
    void duplicateRegistrationChecksActiveTwiceAndDoesNotReturnFailedHistory() {
        var mapper = mock(ForecastTaskMapper.class);
        var service = new ForecastTaskService(mapper, mock(ForecastService.class), new com.fasterxml.jackson.databind.ObjectMapper());
        when(mapper.insert(any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), any()))
                .thenThrow(new DuplicateKeyException("active"));
        when(mapper.findActive("fingerprint")).thenReturn(null, "10001");
        var registration = service.register("fingerprint", "1", "ALL", null, "HOLT", 30);
        assertThat(registration.taskId()).isEqualTo("10001");
        assertThat(registration.owner()).isFalse();
        verify(mapper, times(2)).findActive("fingerprint");
        verify(mapper, never()).latestTask(any());
        service.shutdown();
    }

    @Test
    void concurrentRegistrationReturnsPublishedTaskId() {
        var mapper = mock(ForecastTaskMapper.class);
        var service = new ForecastTaskService(mapper, mock(ForecastService.class), mock(com.fasterxml.jackson.databind.ObjectMapper.class));
        when(mapper.insert(any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), any())).thenThrow(new DuplicateKeyException("active"));
        when(mapper.findActive("fingerprint")).thenReturn("existing-task");
        assertThat(service.register("fingerprint", "1", "ALL", null, "HOLT", 30).taskId()).isEqualTo("existing-task");
    }

    @Test
    void doesNotReturnUnrelatedCompletedRoundWhenActiveTaskDisappears() {
        var mapper = mock(ForecastTaskMapper.class);
        var service = new ForecastTaskService(mapper, mock(ForecastService.class), mock(com.fasterxml.jackson.databind.ObjectMapper.class));
        when(mapper.insert(any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), any())).thenThrow(new DuplicateKeyException("active"));
        var registration = service.register("fingerprint", "1", "ALL", null, "HOLT", 30);
        assertThat(registration.taskId()).isNull();
        assertThat(registration.owner()).isFalse();
        verify(mapper, never()).latestTask(any());
    }

    @Test
    void successfulRegistrationIsTheOnlyOwner() {
        var mapper = mock(ForecastTaskMapper.class);
        var service = new ForecastTaskService(mapper, mock(ForecastService.class), mock(com.fasterxml.jackson.databind.ObjectMapper.class));
        var registration = service.register("fingerprint", "1", "ALL", null, "HOLT", 30);
        assertThat(registration.taskId()).isNotBlank();
        assertThat(registration.owner()).isTrue();
        verify(mapper).insert(any(), org.mockito.ArgumentMatchers.eq("fingerprint"),
                org.mockito.ArgumentMatchers.eq("1"), org.mockito.ArgumentMatchers.eq("ALL"),
                org.mockito.ArgumentMatchers.isNull(), org.mockito.ArgumentMatchers.eq("HOLT"),
                org.mockito.ArgumentMatchers.eq(30), any(LocalDateTime.class));
    }

    @Test
    void forceRefreshCreatesNewTaskInsteadOfReusingSuccessfulRound() throws Exception {
        var mapper = mock(ForecastTaskMapper.class);
        var forecast = mock(ForecastService.class);
        var json = mock(com.fasterxml.jackson.databind.ObjectMapper.class);
        var service = new ForecastTaskService(mapper, forecast, json);
        var object = new ForecastModels.ObjectRequest("1", "ALL", null);
        var snapshot = mock(ForecastService.Snapshot.class);
        when(forecast.prepareSnapshot(any(), any(), org.mockito.ArgumentMatchers.anyInt())).thenReturn(snapshot);
        when(forecast.splitSnapshot(snapshot)).thenReturn(List.of(snapshot));
        when(forecast.fingerprint(snapshot)).thenReturn("fingerprint");
        var id = new AtomicReference<String>();
        when(mapper.insert(any(), any(), any(), any(), any(), any(), org.mockito.ArgumentMatchers.anyInt(), any())).thenAnswer(call -> {
            id.set(call.getArgument(0));
            return 1;
        });
        when(mapper.find(any())).thenAnswer(call -> new ForecastTaskMapper.TaskRow(call.getArgument(0), "fingerprint",
                "1", "ALL", null, "PENDING", null, null, LocalDateTime.now().plusMinutes(1)));
        when(mapper.start(any())).thenReturn(1);
        when(forecast.forecastSnapshot(anyLong(), any(), org.mockito.ArgumentMatchers.eq(false), any()))
                .thenReturn(new ForecastModels.Response("COMPLETED", java.time.LocalDate.now(),
                        java.time.OffsetDateTime.now(), List.of()));
        when(json.writeValueAsString(any())).thenReturn("{}");
        var result = service.submit(1L, new ForecastModels.TaskRequest(List.of(object), "NAIVE", 7, true));
        assertThat(result.tasks().getFirst().taskId()).isEqualTo(id.get());
        verify(mapper, never()).latest(any());
        verify(forecast, timeout(3000)).forecastSnapshot(anyLong(), any(), org.mockito.ArgumentMatchers.eq(false), any());
        service.shutdown();
    }
}
