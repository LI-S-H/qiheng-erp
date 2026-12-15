package com.qiheng.erp.ai.business.forecast.application;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.qiheng.erp.ai.business.forecast.algorithm.ForecastAlgorithmRunner;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.ForecastMapper;
import com.qiheng.erp.ai.capability.python.PythonSandboxRuntime;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import com.qiheng.erp.ai.business.forecast.domain.ForecastModels;
/** 固定预测脚本通过服务层复用真实容器；不访问业务数据库。 */
@EnabledIfEnvironmentVariable(named = "ERP_FORECAST_SANDBOX_IT", matches = "true")
class ForecastServicePoolIT {
    @Test
    void serviceReusesPooledSandboxAndRejectsCancelledTask() throws Exception {
        var mapper = mock(ForecastMapper.class);
        var json = new ObjectMapper().registerModule(new JavaTimeModule());
        var cutoff = LocalDate.of(2026, 12, 3);
        var rows = new ArrayList<ForecastMapper.HistoryRow>();
        for (int i = 0; i < 30; i++) {
            rows.add(new ForecastMapper.HistoryRow(101L, 201L, cutoff.minusDays(i), "件", 0, 1L));
        }
        when(mapper.products(any())).thenReturn(List.of(new ForecastMapper.ProductRow(101L, "甲", "件")));
        when(mapper.history(any(), any(), any(), any())).thenReturn(rows);
        try (var runtime = spy(new PythonSandboxRuntime(json, "erp-ai-sandbox:local"))) {
            var service = new ForecastService(mapper, new ForecastAlgorithmRunner(json), runtime, json,
                    Clock.fixed(Instant.parse("2026-12-04T02:00:00Z"), ZoneId.of("Asia/Shanghai")));
            try {
                var snapshot = service.prepareSnapshot(List.of(new ForecastModels.ObjectRequest("101", "ALL", null)),
                        List.of("MOVING_AVERAGE"), 2);
                for (var id : List.of("first", "second", "third")) {
                    service.registerPooledTask(id);
                    var result = service.forecastSnapshot(7L, snapshot, id);
                    assertThat(result.objects().getFirst().status()).isEqualTo("COMPLETED");
                    service.finishPooledTask(id);
                }
                verify(runtime, times(2)).openSession(startsWith("forecast-pool-"));
                service.registerPooledTask("cancelled");
                service.cancelTask("cancelled");
                var cancelled = service.forecastSnapshot(7L, snapshot, "cancelled");
                assertThat(cancelled.objects().getFirst().status()).isEqualTo("FAILED");
                service.finishPooledTask("cancelled");
                verify(runtime, times(2)).openSession(startsWith("forecast-pool-"));
            } finally {
                service.closePredictionPool();
            }
        }
    }
}
