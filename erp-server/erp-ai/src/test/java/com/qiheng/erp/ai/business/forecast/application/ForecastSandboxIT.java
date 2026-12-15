package com.qiheng.erp.ai.business.forecast.application;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.python.PythonSandboxRuntime;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import com.qiheng.erp.ai.business.forecast.algorithm.ForecastAlgorithmRunner;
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

            // 周内模式完全重复时，平滑后的预测应重复下一周的对应值。
            var weeklySales = new ArrayList<BigDecimal>();
            for (int week = 0; week < 4; week++) {
                for (int day = 1; day <= 7; day++) {
                    weeklySales.add(BigDecimal.valueOf(day));
                }
            }
            var winter = new ForecastAlgorithmRunner(mapper).run(session, weeklySales, "HOLT_WINTERS", 3);
            assertThat(winter.status()).isEqualTo("COMPLETED");
            assertThat(winter.forecast()).containsExactly(new BigDecimal("1.0"), new BigDecimal("2.0"),
                    new BigDecimal("3.0"));

            // 初始概率 0.5、销量 2，接着 14 天为零：2×0.5×0.8^14≈0.04。
            var intermittentSales = new ArrayList<BigDecimal>();
            for (int day = 0; day < 28; day++) {
                intermittentSales.add(day < 7 ? BigDecimal.valueOf(2) : BigDecimal.ZERO);
            }
            var tsb = new ForecastAlgorithmRunner(mapper).run(session, intermittentSales, "TSB", 2);
            assertThat(tsb.status()).isEqualTo("COMPLETED");
            assertThat(tsb.forecast()).containsExactly(new BigDecimal("0.04"), new BigDecimal("0.04"));

            var lightgbmRunner = new ForecastAlgorithmRunner(mapper);
            var lightgbmHistory = new ArrayList<BigDecimal>();
            var lightgbmDates = new ArrayList<LocalDate>();
            for (int index = 0; index < 180; index++) {
                lightgbmHistory.add(BigDecimal.valueOf(index % 7 + 1));
                lightgbmDates.add(LocalDate.of(2026, 1, 1).plusDays(index));
            }
            var lightgbm = lightgbmRunner.runWithDates(session, lightgbmHistory, lightgbmDates,
                    "LIGHTGBM", 7, 180);
            assertThat(lightgbm.status()).isEqualTo("COMPLETED");
            assertThat(lightgbm.forecast()).hasSize(7);
            assertThat(lightgbm.backtest().sampleCount()).isEqualTo(3);
            assertThat(lightgbm.backtest().residualStd()).isNotNull().hasSize(7).allMatch(value -> value != null);
            assertThat(lightgbm.parameters()).containsKey("lightgbmVersion");

            var minimumHistory = lightgbmHistory.subList(0, 29);
            var minimumDates = lightgbmDates.subList(0, 29);
            var minimum = lightgbmRunner.runWithDates(session, minimumHistory, minimumDates,
                    "LIGHTGBM", 1, 180);
            assertThat(minimum.status()).isEqualTo("COMPLETED");
            assertThat(minimum.forecast()).hasSize(1);
        }
    }
}
