package com.qiheng.erp.ai.capability.python;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 分析任务独占的沙箱池；容器只运行模型生成的动态 Python。
 *
 * <p>池位置在任务结束、清理验证通过后才归还；清理失败、执行超时或容器异常时销毁旧容器，
 * 并在后台创建新容器补回容量。池容器以独立 owner 登记，任务结束不会删除池容器。</p>
 */
public final class AnalysisSandboxPool implements AutoCloseable {
    /** 借用总截止时间：排队、容器创建和健康检查共用这 60 秒。 */
    public static final Duration BORROW_TIMEOUT = Duration.ofSeconds(60);
    private static final int CLEANUP_TIMEOUT_SECONDS = 30;
    private static final Duration REBUILD_DELAY = Duration.ofSeconds(5);
    private static final Duration HEARTBEAT_INTERVAL = Duration.ofMinutes(5);
    private static final Duration DEFAULT_IDLE_TIMEOUT = Duration.ofHours(1);
    private static final Logger log = LoggerFactory.getLogger(AnalysisSandboxPool.class);
    private final PythonSandboxRuntime runtime;
    private final ArrayBlockingQueue<Slot> idle;
    private final ArrayList<Slot> slots = new ArrayList<>();
    private final ScheduledExecutorService rebuilds = Executors.newSingleThreadScheduledExecutor();
    private final ScheduledExecutorService heartbeats = Executors.newSingleThreadScheduledExecutor();
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object lifecycle = new Object();

    private static final class Slot {
        private PythonSandboxSession session;
        private String owner;
        private long generation;
        private boolean invalid;
        private boolean rebuilding;
        private boolean rebuilt;
        private long nextAttemptNanos;
    }

    /** 创建固定容量的分析池；容器在首次借用时创建，之后保留复用。 */
    public AnalysisSandboxPool(PythonSandboxRuntime runtime, int size) {
        this(runtime, size, DEFAULT_IDLE_TIMEOUT);
    }

    /** 创建固定容量的分析池；心跳周期按登记 idle 时间的三分之一计算。 */
    public AnalysisSandboxPool(PythonSandboxRuntime runtime, int size, Duration idleTimeout) {
        if (runtime == null || size < 1) {
            throw new IllegalArgumentException("分析沙箱池配置无效");
        }
        this.runtime = runtime;
        this.idle = new ArrayBlockingQueue<>(size);
        for (int index = 0; index < size; index++) {
            var slot = new Slot();
            slots.add(slot);
            idle.add(slot);
        }
        long heartbeatSeconds = Math.max(1, Math.min(HEARTBEAT_INTERVAL.toSeconds(),
                (idleTimeout == null ? DEFAULT_IDLE_TIMEOUT : idleTimeout).toSeconds() / 3));
        // 定期刷新池容器登记时间，避免其他实例的过期清理误删仍在服务的池容器。
        heartbeats.scheduleWithFixedDelay(this::touchOwners, heartbeatSeconds, heartbeatSeconds, TimeUnit.SECONDS);
    }

    /** 刷新本实例池容器登记时间；实例崩溃后心跳停止，遗留容器交给过期清理。 */
    private void touchOwners() {
        for (var slot : List.copyOf(slots)) {
            String owner;
            synchronized (slot) {
                owner = slot.owner;
            }
            if (owner != null) {
                runtime.touchTask(owner);
            }
        }
    }

    /**
     * 借用一个独占分析沙箱；超时或容器不可用时抛出明确异常。
     *
     * @param timeout 排队、创建和健康检查的总等待上限
     * @return 独占租约，调用方必须关闭
     * @throws InterruptedException 等待期间线程被中断
     */
    public Lease borrow(Duration timeout) throws InterruptedException {
        if (timeout == null || timeout.isNegative() || closed.get()) {
            throw new AnalysisSandboxUnavailableException("分析沙箱池不可用");
        }
        long deadline = System.nanoTime() + timeout.toNanos();
        Slot slot = idle.poll(Math.max(0, timeout.toMillis()), TimeUnit.MILLISECONDS);
        if (slot == null) {
            throw new AnalysisSandboxBusyException("分析环境繁忙，本次未执行，请稍后重试。");
        }
        boolean coolingDown;
        synchronized (slot) {
            coolingDown = System.nanoTime() < slot.nextAttemptNanos;
        }
        if (coolingDown) {
            offer(slot);
            throw new AnalysisSandboxUnavailableException("分析环境正在重新创建，请稍后重试。");
        }
        boolean mutating = false;
        try {
            synchronized (slot) {
                if (closed.get()) {
                    destroy(slot);
                    throw new AnalysisSandboxUnavailableException("分析沙箱池已关闭");
                }
                boolean create = slot.session == null || slot.session.isClosed() || slot.invalid;
                mutating = create;
                if (create) {
                    if (slot.session != null) {
                        destroy(slot);
                    }
                    create(slot, deadline);
                } else {
                    prepare(slot.session, deadline);
                }
                slot.invalid = false;
                boolean recreated = create || slot.rebuilt;
                slot.rebuilt = false;
                slot.nextAttemptNanos = 0;
                return new Lease(slot, ++slot.generation, recreated);
            }
        } catch (InterruptedException | RuntimeException error) {
            if (!mutating && error instanceof AnalysisSandboxBusyException) {
                offer(slot);
                throw (AnalysisSandboxBusyException) error;
            }
            // 先释放槽位锁，再启动重建线程，避免重建线程等待当前线程退出锁。
            synchronized (slot) {
                destroy(slot);
            }
            if (!closed.get()) {
                scheduleRebuild(slot);
            }
            if (error instanceof InterruptedException interrupted) {
                throw interrupted;
            }
            if (error instanceof AnalysisSandboxBusyException busy) {
                throw busy;
            }
            throw new AnalysisSandboxUnavailableException("分析环境不可用，旧环境已关闭，新的环境暂不可用，请稍后重试。", error);
        }
    }

    /** 首次借用时创建容器并清空工作区；创建也计入 60 秒总截止时间。 */
    private void create(Slot slot, long deadline) throws InterruptedException {
        String owner = "analysis-pool-" + UUID.randomUUID();
        slot.owner = owner;
        runtime.startTask(owner);
        var session = runtime.openSession(owner);
        slot.session = session;
        prepare(session, deadline);
        runtime.touchTask(owner);
    }

    /** 清理并验证工作区；任何不确定状态都让调用方销毁容器。 */
    private void prepare(PythonSandboxSession session, long deadline) throws InterruptedException {
        int remaining = remainingSeconds(deadline);
        String response = session.runBootstrap(AnalysisSandboxLayout.PREPARE, remaining, deadline);
        if (!AnalysisSandboxLayout.isCleanResponse(response)) {
            log.warn("分析沙箱清理验证失败 response={}", response);
            throw new IllegalStateException("分析沙箱清理验证失败");
        }
    }

    private int remainingSeconds(long deadline) {
        long remaining = deadline - System.nanoTime();
        if (remaining <= 0) {
            throw new AnalysisSandboxBusyException("分析环境准备超时，请稍后重试。");
        }
        return Math.max(1, (int) TimeUnit.NANOSECONDS.toSeconds(remaining));
    }

    private void destroy(Slot slot) {
        try {
            if (slot.session != null) {
                slot.session.close();
            }
        } catch (RuntimeException error) {
            log.warn("分析沙箱容器关闭失败 owner={}", slot.owner, error);
        } finally {
            slot.session = null;
            if (slot.owner != null) {
                try {
                    runtime.finishTask(slot.owner);
                } catch (RuntimeException error) {
                    log.warn("分析池容器登记清理失败 owner={}", slot.owner, error);
                }
                slot.owner = null;
            }
            slot.invalid = false;
            slot.rebuilt = false;
        }
    }

    private void offer(Slot slot) {
        synchronized (lifecycle) {
            if (closed.get()) {
                destroy(slot);
                return;
            }
            if (!idle.offer(slot)) {
                destroy(slot);
            }
        }
    }

    /** 后台补回容量；失败时设置冷却，下一次借用再尝试，不返回假健康容器。 */
    private void scheduleRebuild(Slot slot) {
        synchronized (lifecycle) {
            if (closed.get() || slot.rebuilding) {
                return;
            }
            slot.rebuilding = true;
        }
        try {
            rebuilds.execute(() -> {
                try {
                    synchronized (slot) {
                        if (!closed.get()) {
                            try {
                                create(slot, System.nanoTime() + BORROW_TIMEOUT.toNanos());
                                slot.invalid = false;
                                slot.rebuilt = true;
                                slot.nextAttemptNanos = 0;
                            } catch (InterruptedException error) {
                                Thread.currentThread().interrupt();
                                slot.nextAttemptNanos = System.nanoTime() + REBUILD_DELAY.toNanos();
                            } catch (RuntimeException error) {
                                log.warn("分析沙箱主动重建失败", error);
                                destroy(slot);
                                slot.nextAttemptNanos = System.nanoTime() + REBUILD_DELAY.toNanos();
                            }
                        }
                    }
                } finally {
                    synchronized (slot) {
                        slot.rebuilding = false;
                    }
                    offer(slot);
                }
            });
        } catch (RejectedExecutionException error) {
            synchronized (slot) {
                slot.rebuilding = false;
            }
        }
    }

    @Override
    public void close() {
        var all = new ArrayList<Slot>();
        synchronized (lifecycle) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            idle.drainTo(all);
            all.addAll(slots);
        }
        rebuilds.shutdownNow();
        heartbeats.shutdownNow();
        var seen = new HashSet<Slot>();
        for (var slot : all) {
            if (!seen.add(slot)) {
                continue;
            }
            synchronized (slot) {
                if (slot.session != null || slot.owner != null) {
                    destroy(slot);
                }
            }
        }
    }

    /** 分析任务独占的租约；迟到取消不会影响后续借用者。 */
    public final class Lease implements AutoCloseable {
        private final Slot slot;
        private final long generation;
        private final boolean recreated;
        private boolean returned;

        private Lease(Slot slot, long generation, boolean recreated) {
            this.slot = slot;
            this.generation = generation;
            this.recreated = recreated;
        }

        /** 当前租约是否由本次借用新建或重建。 */
        public boolean recreated() {
            return recreated;
        }

        /** 取得当前任务的沙箱会话；租约失效后抛出不可用异常。 */
        public PythonSandboxSession session() {
            synchronized (slot) {
                if (returned || slot.generation != generation || slot.invalid || slot.session == null
                        || slot.session.isClosed() || closed.get()) {
                    throw new AnalysisSandboxUnavailableException("分析沙箱租约已失效");
                }
                return slot.session;
            }
        }

        /** 执行超时或通信失败时标记失效；容器销毁和补回由 close 完成。 */
        public void cancel() {
            synchronized (slot) {
                if (!returned && slot.generation == generation && !slot.invalid) {
                    slot.invalid = true;
                    if (slot.session != null) {
                        slot.session.cancel();
                    }
                }
            }
        }

        /** 清理通过才归还；清理失败或租约失效则销毁并主动补回。 */
        @Override
        public void close() {
            boolean rebuild = false;
            synchronized (slot) {
                if (returned || slot.generation != generation) {
                    return;
                }
                returned = true;
                if (slot.invalid || slot.session == null || slot.session.isClosed() || closed.get()) {
                    destroy(slot);
                    rebuild = !closed.get();
                } else {
                    try {
                        String response = slot.session.runBootstrap(AnalysisSandboxLayout.PREPARE, CLEANUP_TIMEOUT_SECONDS,
                            System.nanoTime() + Duration.ofSeconds(CLEANUP_TIMEOUT_SECONDS).toNanos());
                        if (!AnalysisSandboxLayout.isCleanResponse(response)) {
                            throw new IllegalStateException("分析沙箱清理验证失败");
                        }
                        slot.invalid = false;
                        slot.nextAttemptNanos = 0;
                        offer(slot);
                    } catch (RuntimeException error) {
                        log.warn("分析沙箱清理失败，销毁并补回 errorType={}", error.getClass().getName());
                        destroy(slot);
                        rebuild = !closed.get();
                    }
                }
            }
            if (rebuild) {
                scheduleRebuild(slot);
            }
        }
    }
}