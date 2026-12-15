package com.qiheng.erp.ai.business.forecast.algorithm;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.python.PythonExecutionResult;
import com.qiheng.erp.ai.capability.python.PythonSandboxSession;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

class ForecastAlgorithmRunnerTest {
    @Test
    void loadsEachNewFixedAlgorithmWithoutChangingVersion() throws Exception {
        var sandbox = mock(PythonSandboxSession.class);
        var runner = new ForecastAlgorithmRunner(new ObjectMapper());
        for (String method : List.of("HOLT_WINTERS", "TSB")) {
            String output = "{\"status\":\"COMPLETED\",\"method\":\"" + method
                    + "\",\"algorithmVersion\":\"forecast-v5\",\"parameters\":{},\"forecast\":[1],"
                    + "\"backtest\":{\"status\":\"INSUFFICIENT_DATA\",\"horizon\":1,\"sampleCount\":0,"
                    + "\"mae\":null,\"bias\":null,\"reason\":\"历史不足\"},\"limitations\":[]}";
            when(sandbox.execute(anyString(), anyInt(), anyInt())).thenReturn(
                    new PythonExecutionResult(true, output, "", output.length(), false, null, null));
            assertThat(runner.run(sandbox, List.of(BigDecimal.ONE), method, 1).method()).isEqualTo(method);
        }
        var scripts = ArgumentCaptor.forClass(String.class);
        verify(sandbox, org.mockito.Mockito.times(2)).execute(scripts.capture(), anyInt(), anyInt());
        assertThat(scripts.getAllValues().get(0)).contains("METHOD = 'HOLT_WINTERS'");
        assertThat(scripts.getAllValues().get(1)).contains("METHOD = 'TSB'");
    }
    @Test
    void executesFixedScriptAndReturnsStructuredResult() throws Exception {
        var sandbox = mock(PythonSandboxSession.class);
        String output = """
                {"status":"COMPLETED","method":"MOVING_AVERAGE","algorithmVersion":"forecast-v5",
                 "parameters":{},"forecast":[7,7],
                 "backtest":{"status":"INSUFFICIENT_DATA","horizon":2,"sampleCount":0,
                             "mae":null,"bias":null,"reason":"历史不足"},"limitations":[]}
                """;
        when(sandbox.execute(anyString(), anyInt(), anyInt())).thenReturn(
                new PythonExecutionResult(true, output, "", output.length(), false, null, null));
        var runner = new ForecastAlgorithmRunner(new ObjectMapper());

        var result = runner.run(sandbox, List.of(new BigDecimal("7")), "MOVING_AVERAGE", 2);

        assertThat(result.forecast()).containsExactly(new BigDecimal("7"), new BigDecimal("7"));
        assertThat(result.backtest().status()).isEqualTo("INSUFFICIENT_DATA");
        var script = ArgumentCaptor.forClass(String.class);
        verify(sandbox).execute(script.capture(), anyInt(), anyInt());
        assertThat(script.getValue()).contains("FORECAST_REQUEST_B64", "def run_request");
        assertThat(script.getValue()).contains("METHOD = 'MOVING_AVERAGE'")
                .doesNotContain("METHOD = 'CROSTON'");
    }

    @Test
    void rejectsUnsupportedMethodAndFailedSandbox() throws Exception {
        var sandbox = mock(PythonSandboxSession.class);
        var runner = new ForecastAlgorithmRunner(new ObjectMapper());
        assertThatThrownBy(() -> runner.run(sandbox, List.of(BigDecimal.ONE), "UNKNOWN", 1))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> runner.run(sandbox, List.of(BigDecimal.ONE), "NAIVE", 1))
                .isInstanceOf(IllegalArgumentException.class);
        when(sandbox.execute(anyString(), anyInt(), anyInt())).thenReturn(
                new PythonExecutionResult(false, "", "error", 0, false, null, "TIMEOUT"));
        assertThatThrownBy(() -> runner.run(sandbox, List.of(BigDecimal.ONE), "MOVING_AVERAGE", 1))
                .isInstanceOf(IllegalStateException.class).hasMessageContaining("TIMEOUT");
    }

    @Test
    void passesDatesAndWindowForLightGbm() throws Exception {
        var sandbox = mock(PythonSandboxSession.class);
        String output = """
                {"status":"COMPLETED","method":"LIGHTGBM","algorithmVersion":"forecast-v5",
                 "parameters":{},"forecast":[1],
                 "backtest":{"status":"INSUFFICIENT_DATA","horizon":1,"sampleCount":0,
                             "mae":null,"bias":null,"reason":"历史不足"},"limitations":[]}
                """;
        when(sandbox.execute(anyString(), anyInt(), anyInt())).thenReturn(
                new PythonExecutionResult(true, output, "", output.length(), false, null, null));
        var runner = new ForecastAlgorithmRunner(new ObjectMapper());

        var result = runner.runWithDates(sandbox, List.of(BigDecimal.ONE),
                List.of(LocalDate.of(2026, 12, 1)), "LIGHTGBM", 1, 180);

        assertThat(result.method()).isEqualTo("LIGHTGBM");
        var script = ArgumentCaptor.forClass(String.class);
        verify(sandbox).execute(script.capture(), anyInt(), anyInt());
        assertThat(script.getValue()).contains("METHOD = 'LIGHTGBM'", "FORECAST_REQUEST_B64");
    }

    @Test
    void rejectsMismatchedDateCount() throws Exception {
        var runner = new ForecastAlgorithmRunner(new ObjectMapper());
        assertThatThrownBy(() -> runner.runWithDates(mock(PythonSandboxSession.class),
                List.of(BigDecimal.ONE, BigDecimal.ONE), List.of(LocalDate.of(2026, 12, 1)),
                "LIGHTGBM", 1, 180)).isInstanceOf(IllegalArgumentException.class);
    }
}
