package com.qiheng.erp.ai.forecast.algorithm;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.python.sandbox.PythonSandboxRuntime;
import java.math.BigDecimal;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** 仅在显式启用且项目沙箱镜像可用时验证真实容器和固定脚本。 */
@EnabledIfEnvironmentVariable(named = "ERP_FORECAST_SANDBOX_IT", matches = "true")
class ForecastSandboxIT {
    @Test
    void fixedForecastRunsInRealSandbox() throws Exception {
        var mapper = new ObjectMapper();
        try (var runtime = new PythonSandboxRuntime(mapper, "erp-ai-sandbox:local");
             var session = runtime.openSession()) {
            var result = new ForecastAlgorithmRunner(mapper).run(session,
                    List.of(new BigDecimal("7"), new BigDecimal("7"), new BigDecimal("7"), new BigDecimal("7"),
                            new BigDecimal("7"), new BigDecimal("7"), new BigDecimal("7")), "MOVING_AVERAGE", 2);
            assertThat(result.status()).isEqualTo("COMPLETED");
            assertThat(result.forecast()).containsExactly(new BigDecimal("7.0"), new BigDecimal("7.0"));
            assertThat(result.backtest().status()).isEqualTo("INSUFFICIENT_DATA");
        }
    }
}
