package com.qiheng.erp.ai.forecast;

import com.qiheng.erp.ai.forecast.algorithm.ForecastAlgorithmResult;
import com.fasterxml.jackson.annotation.JsonIgnore;
import java.math.BigDecimal;
import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** 工作台预测请求与结果；业务 ID 按字符串传输，数量为真实业务单位。 */
public final class ForecastModels {
    private ForecastModels() {}

    /** 计算成功时同时说明隐藏的历史曲线与算法限制，避免用户误解结果。 */
    static String chartReason(ObjectResult item, MethodResult method) {
        if ("COMPLETED".equals(item.status())) {
            var reasons = new ArrayList<String>();
            item.limitations().stream()
                    .filter(note -> note.contains("无法展示历史曲线") || note.contains("没有已确认销售出库"))
                    .forEach(reasons::add);
            if (method != null) {
                method.limitations().stream().filter(note -> !reasons.contains(note)).forEach(reasons::add);
            }
            return reasons.isEmpty() ? null : String.join("；", reasons);
        }
        var reasons = method != null && !method.limitations().isEmpty() ? method.limitations() : item.limitations();
        return reasons.isEmpty() ? null : reasons.getFirst();
    }

    /** 商品、仓库范围、算法和未来天数。 */
    public record Request(List<ObjectRequest> objects, String method, int forecastPeriods) {}

    /** 工作台异步预测请求；强制刷新只影响结果复用，不影响计算指纹。 */
    public record TaskRequest(List<ObjectRequest> objects, String method, int forecastPeriods, boolean forceRefresh) {}
    public record TaskReference(String productId, String warehouseScope, String warehouseId, String taskId) {}
    public record TaskSubmission(List<TaskReference> tasks, @JsonIgnore LocalDate dataCutoff) {
        public TaskSubmission(List<TaskReference> tasks) { this(tasks, null); }
    }
    public record TaskStatus(String taskId, String status, ChartResponse result, String message) {}

    /** ALL 汇总可查询仓库；SPECIFIC 使用指定仓库。 */
    public record ObjectRequest(String productId, String warehouseScope, String warehouseId) {}

    /** 一条独立预测需求：商品、仓库范围及算法。 */
    public record ForecastItem(String productId, String warehouseScope, String warehouseId, String method) {
        ObjectRequest object() { return new ObjectRequest(productId, warehouseScope, warehouseId); }
    }

    /**
     * 按日的真实数量或预测数量。
     *
     * <p>历史点没有预测区间，使用两参构造器；预测点带 95% 近似区间，
     * lower/upper 为 null 表示区间不可用，不表示零。</p>
     */
    public record Point(LocalDate date, BigDecimal quantity, BigDecimal lower, BigDecimal upper) {
        public Point(LocalDate date, BigDecimal quantity) {
            this(date, quantity, null, null);
        }
    }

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
