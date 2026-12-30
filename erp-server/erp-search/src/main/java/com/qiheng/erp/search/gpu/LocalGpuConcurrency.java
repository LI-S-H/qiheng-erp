package com.qiheng.erp.search.gpu;

import java.util.HashMap;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * 本机 Ollama 本地模型调用的统一 GPU 并发闸门。
 *
 * <p>指标提取/重排、领域判断/重排、流程判断改写以及本地向量化共用同一组许可，默认 1 个许可，
 * 可通过系统属性 {@code erp.ai.local-gpu-permits} 或环境变量 {@code ERP_AI_LOCAL_GPU_PERMITS} 调整。
 * 同一线程嵌套获取可重入（只增加持有计数，不重复占用许可），避免上层流程在同线程内再次调用
 * 本地模型时死锁；许可在不同线程间严格公平排队，支持超时、线程中断取消，并在关闭租约时
 * 保证异常路径也会释放许可。</p>
 */
public final class LocalGpuConcurrency {

    private static final String PERMITS_PROPERTY = "erp.ai.local-gpu-permits";
    private static final String PERMITS_ENV = "ERP_AI_LOCAL_GPU_PERMITS";
    private static final LocalGpuConcurrency SHARED = new LocalGpuConcurrency(configuredPermits());

    private final Semaphore slots;
    private final Object holdMonitor = new Object();
    /** 以获取线程为 key 记录重入计数，使租约可在任意线程关闭且不泄漏许可。 */
    private final Map<Thread, Integer> holds = new HashMap<>();

    public LocalGpuConcurrency(int permits) {
        if (permits < 1) {
            throw new IllegalArgumentException("本地 GPU 并发许可必须大于零");
        }
        this.slots = new Semaphore(permits, true);
    }

    public static LocalGpuConcurrency shared() {
        return SHARED;
    }

    /**
     * 获取执行租约。
     *
     * @param timeoutMillis 排队等待上限（毫秒），非正数表示仅尝试一次
     * @return 获取成功返回租约；超时返回 null；线程被中断抛出 InterruptedException 且不持有许可
     */
    public Lease acquire(long timeoutMillis) throws InterruptedException {
        Thread current = Thread.currentThread();
        synchronized (holdMonitor) {
            Integer held = holds.get(current);
            if (held != null && held > 0) {
                holds.put(current, held + 1);
                return new Lease(this, current, true);
            }
        }
        long wait = Math.max(0L, Math.min(timeoutMillis, Long.MAX_VALUE / 2_000_000L));
        boolean acquired = slots.tryAcquire(wait, TimeUnit.MILLISECONDS);
        if (!acquired) {
            return null;
        }
        synchronized (holdMonitor) {
            holds.put(current, 1);
        }
        return new Lease(this, current, false);
    }

    /** 当前线程是否持有许可（含重入）。 */
    public boolean heldByCurrentThread() {
        synchronized (holdMonitor) {
            Integer held = holds.get(Thread.currentThread());
            return held != null && held > 0;
        }
    }

    /** 当前可用许可数（仅用于测试/观测）。 */
    public int availablePermits() {
        return slots.availablePermits();
    }

    private void release(Thread owner) {
        if (owner == null) {
            return;
        }
        boolean releaseSlot;
        synchronized (holdMonitor) {
            Integer held = holds.get(owner);
            if (held == null || held <= 0) {
                return;
            }
            int next = held - 1;
            if (next == 0) {
                holds.remove(owner);
                releaseSlot = true;
            } else {
                holds.put(owner, next);
                releaseSlot = false;
            }
        }
        if (releaseSlot) {
            slots.release();
        }
    }

    private static int configuredPermits() {
        String raw = System.getProperty(PERMITS_PROPERTY);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(PERMITS_ENV);
        }
        if (raw == null || raw.isBlank()) {
            return 1;
        }
        try {
            int value = Integer.parseInt(raw.trim());
            return Math.max(1, value);
        } catch (NumberFormatException ignored) {
            return 1;
        }
    }

    /** 一次模型调用的许可租约；支持 try-with-resources，重复关闭幂等。 */
    public static final class Lease implements AutoCloseable {

        private final LocalGpuConcurrency owner;
        private final Thread ownerThread;
        private final boolean reentrant;
        private final AtomicBoolean closed = new AtomicBoolean();

        private Lease(LocalGpuConcurrency owner, Thread ownerThread, boolean reentrant) {
            this.owner = owner;
            this.ownerThread = ownerThread;
            this.reentrant = reentrant;
        }

        @Override
        public void close() {
            if (closed.compareAndSet(false, true)) {
                owner.release(ownerThread);
            }
        }
    }
}
