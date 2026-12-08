package com.qiheng.erp.ai.forecast;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import org.springframework.stereotype.Service;

/** 将旧接口请求映射到共享预测任务，保持原有完整结果结构。 */
@Service
public class ForecastLegacyService {
    private final ForecastResultService results;
    private final ForecastTaskMapper taskMapper;
    private final ObjectMapper json;

    public ForecastLegacyService(ForecastResultService results, ForecastTaskMapper taskMapper, ObjectMapper json) {
        this.results = results;
        this.taskMapper = taskMapper;
        this.json = json;
    }

    /** 复用同一次 HTTP 请求内的等待，避免旧接口占用请求线程。 */
    public CompletableFuture<ForecastModels.Response> forecast(long userId, ForecastModels.Request request) {
        if (request == null || request.objects() == null || request.objects().isEmpty()
                || request.objects().stream().anyMatch(java.util.Objects::isNull)) {
            throw new IllegalArgumentException("预测对象不能为空");
        }
        var items = request.objects().stream().map(object -> new ForecastModels.ForecastItem(
                object.productId(), object.warehouseScope(), object.warehouseId(), request.method())).toList();
        return execute(userId, items, request.forecastPeriods(), true);
    }

    /**
     * 旧接口只复用含完整结果的成功任务，并保留“缺失完整结果时只重算缺失项一次”的兼容行为。
     *
     * <p>重算后的截止日必须与原始截止日一致；不一致由组装器拒绝，不能把不同日期的结果拼成一次预测。</p>
     */
    private CompletableFuture<ForecastModels.Response> execute(long userId, List<ForecastModels.ForecastItem> items,
                                                                 int periods, boolean retry) {
        var waited = results.submitAndWaitFull(userId, items, periods);
        var prepared = waited.prepared();
        var completion = waited.future().thenComposeAsync(assembled -> {
            var full = new HashMap<String, String>();
            taskMapper.fullResults(prepared.refs().stream().map(ForecastResultService.Ref::taskId).distinct().toList())
                    .forEach(row -> full.put(row.taskId(), row.fullResultJson()));
            var responses = new ArrayList<ForecastModels.Response>();
            var missing = new ArrayList<ForecastModels.ForecastItem>();
            var positions = new ArrayList<Integer>();
            for (int index = 0; index < prepared.refs().size(); index++) {
                var ref = prepared.refs().get(index);
                var entry = assembled.forecastResults().get(index);
                String payload = full.get(ref.taskId());
                if ("COMPLETED".equals(entry.status()) && payload == null && retry) {
                    positions.add(index);
                    missing.add(ref.item());
                    responses.add(null);
                } else if (payload != null && !"TIMEOUT".equals(entry.status())) {
                    responses.add(parse(payload));
                } else {
                    responses.add(failure(assembled, entry));
                }
            }
            if (missing.isEmpty()) {
                return CompletableFuture.completedFuture(ForecastLegacyAssembler.assemble(responses));
            }
            // 活动中的旧任务可能仅保存图表；结束后只对缺失项重算一次。
            return execute(userId, missing, periods, false).thenApply(recomputed -> {
                for (int index = 0; index < positions.size(); index++) {
                    responses.set(positions.get(index), new ForecastModels.Response(recomputed.status(),
                            recomputed.dataCutoff(), recomputed.calculatedAt(), List.of(recomputed.objects().get(index))));
                }
                return ForecastLegacyAssembler.assemble(responses);
            });
        });
        return cancelPropagating(completion, waited.future());
    }

    /** 外层 HTTP 取消时同时注销本次等待，不取消共享预测任务。 */
    private CompletableFuture<ForecastModels.Response> cancelPropagating(
            CompletableFuture<ForecastModels.Response> completion, CompletableFuture<?> waiter) {
        var result = new CompletableFuture<ForecastModels.Response>();
        completion.whenComplete((value, error) -> {
            if (error != null) {
                result.completeExceptionally(error);
            } else {
                result.complete(value);
            }
        });
        result.whenComplete((value, error) -> {
            if (result.isCancelled()) {
                waiter.cancel(false);
                completion.cancel(false);
            }
        });
        return result;
    }

    private ForecastModels.Response parse(String payload) {
        try {
            return json.readValue(payload, ForecastModels.Response.class);
        } catch (java.io.IOException error) {
            throw new IllegalStateException("预测完整结果读取失败", error);
        }
    }

    private ForecastModels.Response failure(ForecastResultAssembler.Response assembled,
                                            ForecastResultAssembler.Entry entry) {
        String status = "COMPLETED".equals(entry.status()) ? "FAILED" : entry.status();
        String reason = entry.reason() == null ? "预测完整结果不可用" : entry.reason();
        var item = new ForecastModels.ObjectResult(entry.productId(), entry.productName(), entry.warehouseScope(),
                entry.warehouseId(), entry.warehouseName(), entry.warehouseStatus(), entry.unitName(), status,
                List.of(), List.of(), List.of(reason));
        return new ForecastModels.Response(status, assembled.dataCutoff(), null, List.of(item));
    }
}