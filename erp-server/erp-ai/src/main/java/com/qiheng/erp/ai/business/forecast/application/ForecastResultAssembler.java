package com.qiheng.erp.ai.business.forecast.application;

import com.qiheng.erp.ai.business.forecast.algorithm.ForecastAlgorithmResult;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

import com.qiheng.erp.ai.business.forecast.domain.ForecastModels;
/** 按请求顺序组合独立预测任务的图表结果，供一次 HTTP 响应直接返回。 */
public final class ForecastResultAssembler {
    private ForecastResultAssembler() {}

    public record Item(String productId, String warehouseScope, String warehouseId, String method,
                       String status, ForecastModels.ChartResponse result, String reason) {}
    public record Entry(String productId, String productName, String warehouseScope, String warehouseId,
                        String warehouseName, Integer warehouseStatus, String unitName, String method, String status,
                        List<ForecastModels.Point> history, List<ForecastModels.Point> forecast,
                        ForecastAlgorithmResult.Backtest backtest, String reason) {}
    public record Response(String status, LocalDate dataCutoff, List<Entry> forecastResults) {}

    /**
     * 成功结果必须与请求对象和本次截止日一致；不可用结果仍保留原始业务对象与原因。
     *
     * <p>截止日一致性是防御性校验：计算指纹包含按日历史，正常情况下同指纹结果必然使用同一天。
     * 一旦不一致就标记失败，避免把另一天的结果静默拼进本次预测。</p>
     */
    public static Response assemble(LocalDate dataCutoff, List<Item> items) {
        var entries = new ArrayList<Entry>();
        for (var item : items) {
            var chart = item.result();
            if (chart != null && chart.objects().size() == 1) {
                var value = chart.objects().getFirst();
                if (Objects.equals(item.productId(), value.productId())
                        && Objects.equals(item.warehouseScope(), value.warehouseScope())
                        && Objects.equals(item.warehouseId(), value.warehouseId())
                        && Objects.equals(dataCutoff, chart.dataCutoff())) {
                    entries.add(new Entry(value.productId(), value.productName(), value.warehouseScope(),
                            value.warehouseId(), value.warehouseName(), value.warehouseStatus(), value.unitName(),
                            item.method(), value.status(), value.history(), value.forecast(), value.backtest(), value.reason()));
                    continue;
                }
            }
            String status = "COMPLETED".equals(item.status()) ? "FAILED" : item.status();
            String reason = "COMPLETED".equals(item.status()) ? reasonForMismatch(item, chart, dataCutoff) : item.reason();
            entries.add(new Entry(item.productId(), "", item.warehouseScope(), item.warehouseId(), null, null,
                    "", item.method(), status, List.of(), List.of(), null, reason));
        }
        long success = entries.stream().filter(value -> "COMPLETED".equals(value.status())).count();
        String status = success == entries.size() && !entries.isEmpty() ? "COMPLETED" : success > 0 ? "PARTIAL"
                : entries.stream().anyMatch(value -> "TIMEOUT".equals(value.status())) ? "TIMEOUT" : "FAILED";
        return new Response(status, dataCutoff, List.copyOf(entries));
    }

    private static String reasonForMismatch(Item item, ForecastModels.ChartResponse chart, LocalDate dataCutoff) {
        if (chart != null && chart.objects().size() == 1 && !Objects.equals(dataCutoff, chart.dataCutoff())) {
            return "结果截止日与本次不一致";
        }
        return "预测结果与请求对象不一致";
    }
}
