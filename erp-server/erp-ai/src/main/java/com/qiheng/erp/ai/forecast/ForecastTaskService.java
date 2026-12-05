package com.qiheng.erp.ai.forecast;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.core.JsonProcessingException;
import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import com.qiheng.erp.ai.python.sandbox.PythonSandboxRuntime;
import jakarta.annotation.PreDestroy;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;

/** 将每个对象的冻结快照登记为一个可跨用户复用的预测轮次。 */
@Service
public class ForecastTaskService {
    private static final Logger log = LoggerFactory.getLogger(ForecastTaskService.class);
    private final ForecastTaskMapper mapper;
    private final ForecastService forecast;
    private final ObjectMapper json;
    private final PythonSandboxRuntime runtime;
    private final ThreadPoolExecutor executor = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(1), new ThreadPoolExecutor.AbortPolicy());
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
    @Value("${forecast.task-deadline-seconds:420}")
    private long deadlineSeconds = 420;

    @Autowired
    public ForecastTaskService(ForecastTaskMapper mapper, ForecastService forecast, ObjectMapper json,
                               PythonSandboxRuntime runtime) {
        this.mapper = mapper;
        this.forecast = forecast;
        this.json = json;
        this.runtime = runtime;
    }

    ForecastTaskService(ForecastTaskMapper mapper, ForecastService forecast, ObjectMapper json) {
        this(mapper, forecast, json, null);
    }

    public ForecastModels.TaskSubmission submit(long userId, ForecastModels.TaskRequest request) {
        if (request == null || request.method() == null || request.objects() == null || request.objects().isEmpty() || request.objects().size() > 3) {
            throw new IllegalArgumentException("工作台最多比较 3 个预测对象");
        }
        List<ForecastModels.TaskReference> tasks = new ArrayList<>();
        var snapshots = forecast.splitSnapshot(forecast.prepareSnapshot(request.objects(), List.of(request.method()), request.forecastPeriods()));
        for (int index = 0; index < request.objects().size(); index++) {
            var object = request.objects().get(index);
            var snapshot = snapshots.get(index);
            String fingerprint = forecast.fingerprint(snapshot);
            if (fingerprint == null) {
                fingerprint = UUID.randomUUID().toString().replace("-", "");
            }
            mapper.expire(fingerprint);
            String active = mapper.findActive(fingerprint);
            if (active != null) {
                tasks.add(new ForecastModels.TaskReference(object.productId(), object.warehouseScope(), object.warehouseId(), active));
                continue;
            }
            var cached = request.forceRefresh() ? null : mapper.latest(fingerprint);
            if (cached != null) {
                tasks.add(new ForecastModels.TaskReference(object.productId(), object.warehouseScope(), object.warehouseId(), cached.taskId()));
                continue;
            }
            var registration = register(fingerprint, object.productId(), object.warehouseScope(), object.warehouseId(),
                    request.method(), request.forecastPeriods());
            String taskId = registration.taskId();
            if (taskId == null) {
                throw new IllegalStateException("预测任务登记失败，请重试");
            }
            var row = mapper.find(taskId);
            if (row == null) {
                throw new IllegalStateException("预测任务不可用，请重试");
            }
            if (registration.owner()) {
                ScheduledFuture<?> deadline = null;
                try {
                    String taskFingerprint = fingerprint;
                    if (runtime != null) {
                        runtime.registerCancellableTask(taskId);
                    }
                    deadline = deadlines.schedule(() -> expireOwnedTask(taskId), deadlineSeconds + 1, TimeUnit.SECONDS);
                    ScheduledFuture<?> taskDeadline = deadline;
                    executor.execute(() -> {
                        try {
                            calculate(taskId, userId, snapshot, taskFingerprint);
                        } finally {
                            taskDeadline.cancel(false);
                        }
                    });
                } catch (RuntimeException error) {
                    if (deadline != null) {
                        deadline.cancel(false);
                    }
                    if (runtime != null) {
                        runtime.finishTask(taskId);
                    }
                    boolean busy = error instanceof RejectedExecutionException;
                    finish(taskId, fingerprint, ForecastTaskStatus.FAILED,
                            errorJson(busy ? "BUSY" : "FAILED", busy ? "预测任务过多，请稍后重试" : "预测任务启动失败，请稍后重试"));
                }
            }
            tasks.add(new ForecastModels.TaskReference(object.productId(), object.warehouseScope(), object.warehouseId(), taskId));
        }
        return new ForecastModels.TaskSubmission(tasks);
    }

    void expireOwnedTask(String taskId) {
        // 到期时先通知本地执行器，数据库故障不能阻止资源取消。
        if (runtime != null) {
            runtime.cancelTask(taskId);
        }
        try {
            mapper.expireTask(taskId);
        } catch (RuntimeException error) {
            log.warn("预测任务超时处理失败 taskId={}", taskId, error);
        }
    }

    record Registration(String taskId, boolean owner) {}

    Registration register(String fingerprint, String productId, String scope, String warehouseId,
                          String method, int periods) {
        String taskId = IdWorker.getIdStr();
        try {
            mapper.insert(taskId, fingerprint, productId, scope, warehouseId, method, periods,
                    LocalDateTime.now().plusSeconds(deadlineSeconds));
            return new Registration(taskId, true);
        } catch (DuplicateKeyException error) {
            for (int attempt = 0; attempt < 2; attempt++) {
                String active = mapper.findActive(fingerprint);
                if (active != null) {
                    return new Registration(active, false);
                }
                if (attempt == 0) {
                    try {
                        Thread.sleep(200);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        throw new IllegalStateException("预测任务登记被中断", interrupted);
                    }
                }
            }
            return new Registration(null, false);
        }
    }

    private void calculate(String taskId, long userId, ForecastService.Snapshot snapshot, String fingerprint) {
        try {
            if (mapper.start(taskId) != 1) {
                if (fingerprint != null) {
                    mapper.expire(fingerprint);
                }
                return;
            }
            var response = forecast.forecastSnapshot(userId, snapshot, false, taskId);
            var chart = toChart(response);
            String objectStatus = chart.objects().isEmpty() ? ForecastTaskStatus.FAILED.name() : chart.objects().getFirst().status();
            if (ForecastTaskStatus.COMPLETED.name().equals(objectStatus)) {
                finish(taskId, fingerprint, ForecastTaskStatus.COMPLETED, json.writeValueAsString(chart));
            } else {
                String reason = chart.objects().isEmpty() || chart.objects().getFirst().reason() == null
                        ? "预测计算失败，请稍后重试" : chart.objects().getFirst().reason();
                ForecastTaskStatus status = ForecastTaskStatus.INSUFFICIENT_DATA.name().equals(objectStatus)
                        ? ForecastTaskStatus.INSUFFICIENT_DATA : ForecastTaskStatus.FAILED;
                finish(taskId, fingerprint, status, errorJson(status.name(), reason));
            }
        } catch (Exception error) {
            log.warn("预测任务失败 taskId={}", taskId, error);
            finish(taskId, fingerprint, ForecastTaskStatus.FAILED, errorJson("FAILED", "预测计算失败，请稍后重试"));
        } finally {
            if (runtime != null) {
                runtime.finishTask(taskId);
            }
        }
    }

    private void finish(String taskId, String fingerprint, ForecastTaskStatus status, String result) {
        if (mapper.finish(taskId, status.name(), result) == 0 && fingerprint != null) {
            mapper.expire(fingerprint);
        }
    }

    private String errorJson(String code, String message) {
        try {
            return json.writeValueAsString(Map.of("forecast", List.of(), "error", Map.of("code", code, "message", message)));
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("预测错误结果无法序列化", error);
        }
    }

    public ForecastModels.TaskStatus status(String taskId) {
        var row = mapper.find(taskId);
        if (row == null) {
            throw new IllegalArgumentException("预测任务不存在或已过期");
        }
        mapper.expire(row.fingerprint());
        row = mapper.find(taskId);
        try {
            boolean completed = ForecastTaskStatus.COMPLETED.name().equals(row.status());
            var result = !completed || row.resultJson() == null ? null : json.readValue(row.resultJson(), ForecastModels.ChartResponse.class);
            if (result != null) {
                result = forecast.refreshChartMetadata(result);
            }
            var message = !completed && row.resultJson() != null
                    ? json.readTree(row.resultJson()).path("error").path("message").asText(null) : null;
            return new ForecastModels.TaskStatus(taskId, row.status(), result, message);
        } catch (Exception error) {
            throw new IllegalStateException("预测结果读取失败", error);
        }
    }

    private ForecastModels.ChartResponse toChart(ForecastModels.Response response) {
        var start = response.dataCutoff().minusDays(29);
        var objects = response.objects().stream().map(item -> {
            var method = item.methods().isEmpty() ? null : item.methods().getFirst();
            String reason = ForecastModels.chartReason(item, method);
            return new ForecastModels.ChartObject(item.productId(), item.productName(), item.warehouseScope(),
                    item.warehouseId(), item.warehouseName(), item.warehouseStatus(), item.unitName(), item.status(),
                    item.history().stream().filter(point -> !point.date().isBefore(start)).toList(),
                    method == null ? List.of() : method.forecast(), method == null ? null : method.backtest(), reason);
        }).toList();
        return new ForecastModels.ChartResponse(response.status(), response.dataCutoff(), objects);
    }

    @PreDestroy
    public void shutdown() {
        deadlines.shutdownNow();
        executor.shutdown();
    }
}
