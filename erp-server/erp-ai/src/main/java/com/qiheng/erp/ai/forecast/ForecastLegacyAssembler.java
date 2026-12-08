package com.qiheng.erp.ai.forecast;

import java.time.LocalDate;
import java.time.OffsetDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/** 汇总各任务的完整结果，供旧预测接口保留原有响应结构。 */
final class ForecastLegacyAssembler {
    private ForecastLegacyAssembler() {}

    /** 合并同一截止日的一组单对象结果，不能用图表裁剪结果代替完整结果。 */
    static ForecastModels.Response assemble(List<ForecastModels.Response> responses) {
        if (responses == null || responses.isEmpty()) {
            throw new IllegalArgumentException("预测完整结果不能为空");
        }
        LocalDate cutoff = responses.getFirst().dataCutoff();
        var objects = new ArrayList<ForecastModels.ObjectResult>();
        OffsetDateTime calculatedAt = null;
        for (var response : responses) {
            if (response == null || response.objects() == null || response.objects().size() != 1) {
                throw new IllegalArgumentException("预测完整结果不完整");
            }
            var object = response.objects().getFirst();
            if (!Objects.equals(cutoff, response.dataCutoff())) {
                // 重算可能跨天；只标记该项失败，不能把不同截止日的结果拼成一次预测，也不能把用户请求报成 500。
                object = new ForecastModels.ObjectResult(object.productId(), object.productName(),
                        object.warehouseScope(), object.warehouseId(), object.warehouseName(),
                        object.warehouseStatus(), object.unitName(), "FAILED", List.of(), List.of(),
                        List.of("结果截止日与本次不一致"));
            }
            objects.add(object);
            if (response.calculatedAt() != null && (calculatedAt == null || response.calculatedAt().isAfter(calculatedAt))) {
                calculatedAt = response.calculatedAt();
            }
        }
        String status = objects.stream().allMatch(item -> "COMPLETED".equals(item.status())) ? "COMPLETED"
                : objects.stream().allMatch(item -> "INSUFFICIENT_DATA".equals(item.status())) ? "INSUFFICIENT_DATA"
                : objects.stream().allMatch(item -> "FAILED".equals(item.status())) ? "FAILED" : "PARTIAL";
        return new ForecastModels.Response(status, cutoff, calculatedAt, List.copyOf(objects));
    }
}