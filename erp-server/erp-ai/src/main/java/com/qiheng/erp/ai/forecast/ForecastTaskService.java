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
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/** 将每个对象的冻结快照登记为一个可跨用户复用的预测轮次。 */
@Service
public class ForecastTaskService {
    private static final Logger log = LoggerFactory.getLogger(ForecastTaskService.class);
    private final ForecastTaskMapper mapper;
    private final ForecastService forecast;
    private final ObjectMapper json;
    private final PythonSandboxRuntime runtime;
    private final ThreadPoolExecutor executor;
    private final ScheduledExecutorService deadlines = Executors.newSingleThreadScheduledExecutor();
    @Value("${forecast.task-deadline-seconds:420}")
    private long deadlineSeconds = 420;

    @Autowired
    public ForecastTaskService(ForecastTaskMapper mapper, ForecastService forecast, ObjectMapper json,
                               PythonSandboxRuntime runtime, @Value("${forecast.queue-capacity:14}") int queueCapacity) {
        this.mapper = mapper;
        this.forecast = forecast;
        this.json = json;
        this.runtime = runtime;
        this.executor = new ThreadPoolExecutor(2, 2, 0, TimeUnit.SECONDS,
                new ArrayBlockingQueue<>(queueCapacity), new ThreadPoolExecutor.AbortPolicy());
    }

    public ForecastTaskService(ForecastTaskMapper mapper, ForecastService forecast, ObjectMapper json,
                               PythonSandboxRuntime runtime) {
        this(mapper, forecast, json, runtime, 14);
    }

    ForecastTaskService(ForecastTaskMapper mapper, ForecastService forecast, ObjectMapper json) {
        this(mapper, forecast, json, null);
    }

    public ForecastModels.TaskSubmission submit(long userId, ForecastModels.TaskRequest request) {
        if (request == null || request.method() == null || request.objects() == null || request.objects().isEmpty()
                || request.objects().stream().anyMatch(java.util.Objects::isNull)) {
            throw new IllegalArgumentException("预测对象不能为空或包含空项");
        }
        if (request.objects().size() > 3) {
            throw new IllegalArgumentException("工作台最多比较 3 个预测对象");
        }
        var items = request.objects().stream().map(item -> new ForecastModels.ForecastItem(
                item.productId(), item.warehouseScope(), item.warehouseId(), request.method())).toList();
        return submitItems(userId, items, request.forecastPeriods(), request.forceRefresh());
    }

    /** 批量取得同一数据快照后，仅登记显式请求的对象与算法组合。 */
    public ForecastModels.TaskSubmission submitItems(long userId, List<ForecastModels.ForecastItem> items,
                                                      int forecastPeriods, boolean forceRefresh) {
        var snapshots = forecast.prepareItemSnapshots(items, forecastPeriods);
        return submitSnapshots(userId, items, snapshots, forecastPeriods, forceRefresh, false);
    }

    /** 完整结果入口只复用有完整快照的成功任务，进行中任务仍优先合并。 */
    public ForecastModels.TaskSubmission submitItemsFull(long userId, List<ForecastModels.ForecastItem> items,
                                                          int forecastPeriods) {
        var snapshots = forecast.prepareItemSnapshots(items, forecastPeriods);
        return submitSnapshots(userId, items, snapshots, forecastPeriods, false, true);
    }

    private ForecastModels.TaskSubmission submitSnapshots(long userId, List<ForecastModels.ForecastItem> items,
            List<ForecastService.Snapshot> snapshots, int forecastPeriods, boolean forceRefresh, boolean requireFull) {
        List<ForecastModels.TaskReference> tasks = new ArrayList<>();
        for (int index = 0; index < items.size(); index++) {
            var object = items.get(index);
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
            var cached = forceRefresh ? null : requireFull ? mapper.latestFull(fingerprint) : mapper.latest(fingerprint);
            if (cached != null) {
                tasks.add(new ForecastModels.TaskReference(object.productId(), object.warehouseScope(), object.warehouseId(), cached.taskId()));
                continue;
            }
            var registration = register(fingerprint, object.productId(), object.warehouseScope(), object.warehouseId(),
                    object.method(), forecastPeriods, forceRefresh);
            String taskId = registration.taskId();
            if (taskId == null) {
                throw new ForecastRetryableException("预测任务状态已变化，请重试");
            }
            var row = mapper.find(taskId);
            if (row == null) {
                throw new ForecastRetryableException("预测任务不可用，请重试");
            }
            if (registration.owner()) {
                String taskFingerprint = fingerprint;
                Runnable enqueue = () -> enqueue(taskId, userId, snapshot, taskFingerprint);
                if (TransactionSynchronizationManager.isSynchronizationActive()) {
                    TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
                        @Override public void afterCommit() { deadlines.execute(enqueue); }
                    });
                } else {
                    enqueue.run();
                }
            }
            tasks.add(new ForecastModels.TaskReference(object.productId(), object.warehouseScope(), object.warehouseId(), taskId));
        }
        return new ForecastModels.TaskSubmission(tasks, snapshots.getFirst().cutoff());
    }

    /** 只在任务记录提交后投递，避免工作线程看不到尚未提交的数据。 */
    private void enqueue(String taskId, long userId, ForecastService.Snapshot snapshot, String fingerprint) {
        ScheduledFuture<?> deadline = null;
        try {
            if (runtime != null) {
                runtime.registerCancellableTask(taskId);
                forecast.registerPooledTask(taskId);
            }
            // 任务截止时间由数据库生成；这里按配置时长留出少量余量再触发取消，避免应用与数据库时钟偏差。
            long delayMillis = Math.max(1, deadlineSeconds + 5) * 1000L;
            deadline = deadlines.schedule(() -> expireOwnedTask(taskId), delayMillis, TimeUnit.MILLISECONDS);
            ScheduledFuture<?> taskDeadline = deadline;
            executor.execute(() -> {
                try { calculate(taskId, userId, snapshot, fingerprint); }
                finally { taskDeadline.cancel(false); }
            });
        } catch (RuntimeException error) {
            if (deadline != null) deadline.cancel(false);
            if (runtime != null) {
                forecast.finishPooledTask(taskId);
                runtime.finishTask(taskId);
            }
            boolean busy = error instanceof RejectedExecutionException;
            finish(taskId, fingerprint, ForecastTaskStatus.FAILED,
                    errorJson(busy ? "BUSY" : "FAILED", busy ? "预测任务过多，请稍后重试" : "预测任务启动失败，请稍后重试"));
        }
    }

    void expireOwnedTask(String taskId) {
        boolean shouldCancel;
        try {
            shouldCancel = mapper.expireTask(taskId) > 0;
            if (!shouldCancel) {
                // 等待轮询可能已先把任务标为 TIMEOUT；此时仍应停止对应执行。
                var row = mapper.find(taskId);
                shouldCancel = row != null && ForecastTaskStatus.TIMEOUT.name().equals(row.status());
            }
        } catch (RuntimeException error) {
            log.warn("预测任务超时处理失败 taskId={}", taskId, error);
            return;
        }
        if (!shouldCancel) {
            // 任务已完成，或数据库仍未到截止时间；不能杀正在执行的计算。
            return;
        }
        // 池清理可能持有租约锁；不能阻塞全部任务共用的截止调度线程。
        if (runtime != null) {
            Thread.ofVirtual().start(() -> {
                forecast.cancelTask(taskId);
                runtime.cancelTask(taskId);
            });
        }
    }

    record Registration(String taskId, boolean owner) {}

    /**
     * 登记单对象单算法任务，返回任务 ID 与是否由本次请求创建。
     *
     * <p>插入撞活动指纹唯一键时，先复用刚发布的活动任务。若活动任务已经结束，普通请求可再查
     * 同指纹最新成功结果复用；强制刷新不能把更早的成功结果伪装成本次刷新，只能返回空登记。
     * 调用方收到空登记时给出可重试错误，不编造任务 ID。只有唯一键冲突进入该分支，
     * 其他数据库异常继续向上抛出。</p>
     */
    Registration register(String fingerprint, String productId, String scope, String warehouseId,
                          String method, int periods, boolean forceRefresh) {
        String taskId = IdWorker.getIdStr();
        try {
            mapper.insert(taskId, fingerprint, productId, scope, warehouseId, method, periods, deadlineSeconds);
            return new Registration(taskId, true);
        } catch (DuplicateKeyException error) {
            for (int attempt = 0; attempt < 2; attempt++) {
                String active = mapper.findActiveCurrent(fingerprint);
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
            if (!forceRefresh) {
                var cached = mapper.latest(fingerprint);
                if (cached != null) {
                    return new Registration(cached.taskId(), false);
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
            var response = forecast.forecastSnapshot(userId, snapshot, taskId);
            var chart = toChart(response);
            String objectStatus = chart.objects().isEmpty() ? ForecastTaskStatus.FAILED.name() : chart.objects().getFirst().status();
            if (ForecastTaskStatus.COMPLETED.name().equals(objectStatus)) {
                finishWithFull(taskId, fingerprint, ForecastTaskStatus.COMPLETED,
                        json.writeValueAsString(chart), json.writeValueAsString(response));
            } else {
                String reason = chart.objects().isEmpty() || chart.objects().getFirst().reason() == null
                        ? "预测计算失败，请稍后重试" : chart.objects().getFirst().reason();
                ForecastTaskStatus status = ForecastTaskStatus.INSUFFICIENT_DATA.name().equals(objectStatus)
                        ? ForecastTaskStatus.INSUFFICIENT_DATA : ForecastTaskStatus.FAILED;
                finishWithFull(taskId, fingerprint, status, errorJson(status.name(), reason), json.writeValueAsString(response));
            }
        } catch (Exception error) {
            log.warn("预测任务失败 taskId={}", taskId, error);
            finish(taskId, fingerprint, ForecastTaskStatus.FAILED, errorJson("FAILED", "预测计算失败，请稍后重试"));
        } finally {
            if (runtime != null) {
                forecast.finishPooledTask(taskId);
                runtime.finishTask(taskId);
            }
        }
    }

    private void finish(String taskId, String fingerprint, ForecastTaskStatus status, String result) {
        if (mapper.finish(taskId, status.name(), result) == 0 && fingerprint != null) {
            mapper.expire(fingerprint);
        }
    }

    private void finishWithFull(String taskId, String fingerprint, ForecastTaskStatus status, String result, String full) {
        if (mapper.finishWithFull(taskId, status.name(), result, full) == 0 && fingerprint != null) {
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

    /** 批量读取本次请求引用的任务，超时状态由数据库按截止时间收敛。 */
    record BatchStatus(ForecastModels.TaskStatus status, LocalDateTime completedAt) {}
    Map<String, BatchStatus> statuses(List<String> taskIds) {
        if (taskIds.isEmpty()) return Map.of();
        mapper.expireMany(taskIds);
        var result = new java.util.HashMap<String, BatchStatus>();
        for (var row : mapper.findMany(taskIds)) {
            try {
                boolean completed = ForecastTaskStatus.COMPLETED.name().equals(row.status());
                var chart = !completed || row.resultJson() == null ? null
                        : json.readValue(row.resultJson(), ForecastModels.ChartResponse.class);
                var message = !completed && row.resultJson() != null
                        ? json.readTree(row.resultJson()).path("error").path("message").asText(null) : null;
                result.put(row.taskId(), new BatchStatus(new ForecastModels.TaskStatus(row.taskId(), row.status(), chart, message), row.completedAt()));
            } catch (Exception error) {
                // 单条坏结果只影响对应预测项，不能让整批等待者一起失败。
                log.warn("预测结果读取失败 taskId={}", row.taskId(), error);
                result.put(row.taskId(), new BatchStatus(new ForecastModels.TaskStatus(row.taskId(), "FAILED", null,
                        "预测结果读取失败，请重新计算"), row.completedAt()));
            }
        }
        return result;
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
