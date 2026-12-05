package com.qiheng.erp.ai.forecast.algorithm;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/** 单个算法对一条日序列的结果；未计算时返回原因而不构造零值。 */
public record ForecastAlgorithmResult(String status, String method, String algorithmVersion,
                                      Map<String, Object> parameters, List<BigDecimal> forecast,
                                      Backtest backtest, List<String> limitations) {
    /** 回测以预测跨度为窗口，sampleCount 为有效回测起点数。 */
    public record Backtest(String status, int horizon, int sampleCount, BigDecimal mae,
                           BigDecimal bias, String reason) {
    }
}
