package com.qiheng.erp.ai.capability.python;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.business.forecast.algorithm.ForecastAlgorithmRunner;
import java.math.BigDecimal;
import java.time.Duration;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** 在真实容器内验证固定算法复用与任务目录清理。 */
@EnabledIfEnvironmentVariable(named = "ERP_FORECAST_SANDBOX_IT", matches = "true")
class PredictionSandboxPoolIT {
    @Test
    void reusedContainerDoesNotRetainPriorWorkspace() throws Exception {
        var mapper = new ObjectMapper();
        var runner = new ForecastAlgorithmRunner(mapper);
        try (var runtime = new PythonSandboxRuntime(mapper, "erp-ai-sandbox:local");
             var pool = new PredictionSandboxPool(runtime, 1)) {
            PythonSandboxSession first;
            try (var lease = pool.borrow(Duration.ofSeconds(5))) {
                first = lease.session();
                var result = runner.run(first, List.of(BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE,
                        BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE, BigDecimal.ONE), "MOVING_AVERAGE", 2);
                assertThat(result.forecast()).containsExactly(new BigDecimal("1.0"), new BigDecimal("1.0"));
            }
            try (var lease = pool.borrow(Duration.ofSeconds(5))) {
                assertThat(lease.session()).isSameAs(first);
                assertThat(lease.session().runBootstrap("import os; print('EMPTY=' + str(os.listdir('/tmp/erp-analysis') == []))"))
                        .contains("EMPTY=True");
            }
        }
    }

    @Test
    void timedOutExecutionCanInvalidateAndReplaceItsContainer() throws Exception {
        try (var runtime = new PythonSandboxRuntime(new ObjectMapper(), "erp-ai-sandbox:local");
             var pool = new PredictionSandboxPool(runtime, 1)) {
            PythonSandboxSession timedOut;
            try (var lease = pool.borrow(Duration.ofSeconds(5))) {
                timedOut = lease.session();
                var result = timedOut.execute("import time; time.sleep(3)", 1, 512);
                assertThat(result.errorType()).isEqualTo("TIMEOUT");
                lease.cancel();
            }
            try (var next = pool.borrow(Duration.ofSeconds(5))) {
                assertThat(next.session()).isNotSameAs(timedOut);
                assertThat(next.session().execute("print('ready')", 10, 512).success()).isTrue();
            }
        }
    }
}
