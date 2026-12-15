package com.qiheng.erp.ai.business.forecast.algorithm;

import java.math.BigDecimal;
import java.util.List;
import java.util.Map;

/** 单个算法对一条日序列的结果；未计算时返回原因而不构造零值。 */
public record ForecastAlgorithmResult(String status, String method, String algorithmVersion,
                                      Map<String, Object> parameters, List<BigDecimal> forecast,
                                      Backtest backtest, List<String> limitations) {
    /**
     * 回测以预测跨度为窗口，sampleCount 为有效回测起点数。
     *
     * <p>residualStd 按预测步长保存回测误差的样本标准差，供预测区间使用；
     * 回测不足或某个步长有效误差少于 2 个时对应位置为 null。</p>
     */
    public record Backtest(String status, int horizon, int sampleCount, BigDecimal mae,
                           BigDecimal bias, List<BigDecimal> residualStd, String reason) {
    }
}
