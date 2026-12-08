package com.qiheng.erp.ai.forecast;

import jakarta.annotation.PreDestroy;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 一次 HTTP 请求内登记并等待多对象预测任务，按请求顺序直接返回图表结果。
 *
 * <p>不再持久化批次：请求项与任务 ID 的对应关系、本次截止日和等待截止时间只保存在内存容器里。
 * 服务重启或 HTTP 断开后不恢复本次等待，用户重新发起时按计算指纹复用活动任务或成功结果。</p>
 */
@Service
public class ForecastResultService {
    public record Request(List<ForecastModels.ForecastItem> forecastItems, int forecastPeriods, boolean forceRefresh) {}
    public record Ref(ForecastModels.ForecastItem item, String taskId) {}
    /** 本次请求的冻结上下文：任务引用和提交时确定的截止日。 */
    public record Prepared(List<Ref> refs, LocalDate dataCutoff) {}
    /** 已登记任务及对应的等待结果，供旧接口同时读取任务引用和完整结果。 */
    public record Waited(Prepared prepared, CompletableFuture<ForecastResultAssembler.Response> future) {}
    private record Waiter(Prepared prepared, LocalDateTime deadline,
                          CompletableFuture<ForecastResultAssembler.Response> future) {}

    private final ForecastTaskService tasks;
    private final ConcurrentHashMap<CompletableFuture<ForecastResultAssembler.Response>, Waiter> waiters =
            new ConcurrentHashMap<>();
    private final AtomicInteger waiterCount = new AtomicInteger();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();
    @Value("${forecast.waiter-limit:1024}")
    private int waiterLimit = 1024;
    @Value("${forecast.waiter-timeout-seconds:420}")
    private long waiterTimeoutSeconds = 420;

    @Autowired
    public ForecastResultService(ForecastTaskService tasks) {
        this(tasks, true);
    }

    /** 单元测试可关闭定时轮询，避免后台线程干扰断言。 */
    ForecastResultService(ForecastTaskService tasks, boolean schedule) {
        this.tasks = tasks;
        if (schedule) {
            scheduler.scheduleWithFixedDelay(this::checkWaiters, 1, 1, TimeUnit.SECONDS);
        }
    }

    /** 工作台入口：登记本次请求项并等待统一结果。 */
    public CompletableFuture<ForecastResultAssembler.Response> submitAndWait(long userId, Request request) {
        if (request == null || request.forecastItems() == null || request.forecastItems().isEmpty()) {
            throw new IllegalArgumentException("预测项不能为空");
        }
        reserveWaiter();
        Prepared prepared;
        try {
            prepared = submit(userId, request.forecastItems(), request.forecastPeriods(), request.forceRefresh(), false);
        } catch (RuntimeException error) {
            waiterCount.decrementAndGet();
            throw error;
        }
        return waitReserved(prepared);
    }

    /** 旧接口入口：在登记前预留等待名额，并直接取得任务引用和等待结果。 */
    public Waited submitAndWaitFull(long userId, List<ForecastModels.ForecastItem> items, int periods) {
        if (items == null || items.isEmpty()) {
            throw new IllegalArgumentException("预测项不能为空");
        }
        reserveWaiter();
        Prepared prepared;
        try {
            prepared = submit(userId, items, periods, false, true);
        } catch (RuntimeException error) {
            waiterCount.decrementAndGet();
            throw error;
        }
        return new Waited(prepared, waitReserved(prepared));
    }

    /** 登记任务并返回本次请求的任务引用；每项独立登记和投递，不在外层事务中等待整批。 */
    public Prepared submit(long userId, List<ForecastModels.ForecastItem> items, int periods,
                           boolean forceRefresh, boolean requireFull) {
        var submission = requireFull
                ? tasks.submitItemsFull(userId, items, periods)
                : tasks.submitItems(userId, items, periods, forceRefresh);
        var refs = new ArrayList<Ref>();
        for (int index = 0; index < items.size(); index++) {
            refs.add(new Ref(items.get(index), submission.tasks().get(index).taskId()));
        }
        return new Prepared(List.copyOf(refs), submission.dataCutoff());
    }

    /** 等待任务结束或本次等待到期；HTTP 断开只注销本次等待，不取消共享任务。 */
    public CompletableFuture<ForecastResultAssembler.Response> wait(Prepared prepared) {
        reserveWaiter();
        return waitReserved(prepared);
    }

    private CompletableFuture<ForecastResultAssembler.Response> waitReserved(Prepared prepared) {
        var future = new CompletableFuture<ForecastResultAssembler.Response>();
        var waiter = new Waiter(prepared, LocalDateTime.now().plusSeconds(waiterTimeoutSeconds), future);
        waiters.put(future, waiter);
        future.whenComplete((value, error) -> {
            waiters.remove(future);
            waiterCount.decrementAndGet();
        });
        // 登记后立即检查一次：复用已成功的结果不必等待轮询。
        try {
            tryComplete(waiter, tasks.statuses(taskIds(prepared)));
        } catch (RuntimeException error) {
            future.completeExceptionally(error);
        }
        return future;
    }

    /** 一次轮询读取全部等待者的任务，去重后只访问一次数据库。 */
    void checkWaiters() {
        var snapshot = List.copyOf(waiters.values());
        if (snapshot.isEmpty()) {
            return;
        }
        var ids = snapshot.stream().flatMap(waiter -> taskIds(waiter.prepared()).stream()).distinct().toList();
        Map<String, ForecastTaskService.BatchStatus> statuses;
        try {
            statuses = tasks.statuses(ids);
        } catch (RuntimeException error) {
            snapshot.forEach(waiter -> waiter.future().completeExceptionally(error));
            return;
        }
        for (var waiter : snapshot) {
            try {
                tryComplete(waiter, statuses);
            } catch (RuntimeException error) {
                waiter.future().completeExceptionally(error);
            }
        }
    }

    private void tryComplete(Waiter waiter, Map<String, ForecastTaskService.BatchStatus> statuses) {
        if (waiter.future().isDone()) {
            return;
        }
        var prepared = waiter.prepared();
        boolean timedOut = !LocalDateTime.now().isBefore(waiter.deadline());
        var items = new ArrayList<ForecastResultAssembler.Item>();
        boolean finished = true;
        for (var ref : prepared.refs()) {
            var task = statuses.get(ref.taskId());
            if (task == null) {
                items.add(new ForecastResultAssembler.Item(ref.item().productId(), ref.item().warehouseScope(),
                        ref.item().warehouseId(), ref.item().method(), "FAILED", null, "预测任务不存在"));
                continue;
            }
            var status = task.status();
            String code = status.status();
            if ("PENDING".equals(code) || "RUNNING".equals(code)) {
                finished = false;
                if (timedOut) {
                    code = "TIMEOUT";
                }
            }
            String reason = "TIMEOUT".equals(code) && status.message() == null
                    ? "本次等待超时" : status.message();
            items.add(new ForecastResultAssembler.Item(ref.item().productId(), ref.item().warehouseScope(),
                    ref.item().warehouseId(), ref.item().method(), code, status.result(), reason));
        }
        if (!finished && !timedOut) {
            return;
        }
        waiter.future().complete(ForecastResultAssembler.assemble(prepared.dataCutoff(), items));
    }

    private List<String> taskIds(Prepared prepared) {
        return prepared.refs().stream().map(Ref::taskId).distinct().toList();
    }

    /** 先占名额再登记任务，避免等待上限只在计算任务已经投递后才生效。 */
    private void reserveWaiter() {
        if (waiterCount.incrementAndGet() > waiterLimit) {
            waiterCount.decrementAndGet();
            throw new ForecastRetryableException("预测等待请求过多，请稍后重试");
        }
    }

    @PreDestroy
    public void shutdown() {
        scheduler.shutdownNow();
        waiters.keySet().forEach(future -> future.completeExceptionally(new IllegalStateException("预测服务已停止")));
    }
}