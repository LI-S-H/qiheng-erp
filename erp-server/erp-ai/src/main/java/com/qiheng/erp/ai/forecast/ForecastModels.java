package com.qiheng.erp.ai.forecast;

import com.qiheng.erp.ai.forecast.algorithm.ForecastAlgorithmResult;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.List;
import java.util.Map;

/** 工作台预测请求与结果；业务 ID 按字符串传输，数量为真实业务单位。 */
public final class ForecastModels {
    private ForecastModels() {}

    /** 计算成功也需说明被隐藏的历史曲线，避免用户误以为没有历史数据。 */
    static String chartReason(ObjectResult item, MethodResult method) {
        if ("COMPLETED".equals(item.status())) {
            return item.limitations().stream().filter(note -> note.contains("无法展示历史曲线")).findFirst().orElse(null);
        }
        var reasons = method != null && !method.limitations().isEmpty() ? method.limitations() : item.limitations();
        return reasons.isEmpty() ? null : reasons.getFirst();
    }

    /** 商品、仓库范围、算法和未来天数。 */
    public record Request(List<ObjectRequest> objects, String method, int forecastPeriods) {}

    /** 工作台异步预测请求；强制刷新只影响结果复用，不影响计算指纹。 */
    public record TaskRequest(List<ObjectRequest> objects, String method, int forecastPeriods, boolean forceRefresh) {}
    public record TaskReference(String productId, String warehouseScope, String warehouseId, String taskId) {}
    public record TaskSubmission(List<TaskReference> tasks) {}
    public record TaskStatus(String taskId, String status, ChartResponse result, String message) {}

    /** ALL 汇总可查询仓库；SPECIFIC 使用指定仓库。 */
    public record ObjectRequest(String productId, String warehouseScope, String warehouseId) {}

    /** 按日的真实数量或预测数量。 */
    public record Point(LocalDate date, BigDecimal quantity) {}

    /** 每种方法的结果与原始回测状态。 */
    public record MethodResult(String method, String status, @JsonIgnore String algorithmVersion, @JsonIgnore Map<String, Object> parameters,
            List<Point> forecast, ForecastAlgorithmResult.Backtest backtest, List<String> limitations,
            OffsetDateTime calculatedAt) {}

    /** 每个商品及仓库组合独立返回状态，避免失败伪装为零。 */
    public record ObjectResult(String productId, String productName, String warehouseScope, String warehouseId,
            String warehouseName, Integer warehouseStatus, String unitName, String status,
            List<Point> history, List<MethodResult> methods, List<String> limitations) {}

    /** 本次的历史截止日及分对象结果。 */
    public record Response(String status, LocalDate dataCutoff, OffsetDateTime calculatedAt, List<ObjectResult> objects) {}

    /** 展示接口中的对象、最近历史、预测点和失败原因。 */
    public record ChartObject(String productId, String productName, String warehouseScope, String warehouseId,
            String warehouseName, Integer warehouseStatus, String unitName, String status,
            List<Point> history, List<Point> forecast, ForecastAlgorithmResult.Backtest backtest, String reason) {
        public ChartObject(String productId, String productName, String warehouseScope, String warehouseId,
                String warehouseName, Integer warehouseStatus, String unitName, String status,
                List<Point> history, List<Point> forecast, String reason) {
            this(productId, productName, warehouseScope, warehouseId, warehouseName, warehouseStatus, unitName,
                    status, history, forecast, null, reason);
        }
    }

    /** 工作台绘图所需的预测结果，历史裁剪不影响算法计算。 */
    public record ChartResponse(String status, LocalDate dataCutoff, List<ChartObject> objects) {}
}
