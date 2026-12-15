package com.qiheng.erp.ai.capability.python;

import java.time.Duration;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/** 仅供固定预测脚本使用的独占沙箱池，不接受智能体生成的 Python 代码。 */
public final class PredictionSandboxPool implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(PredictionSandboxPool.class);
    private static final String CLEAN = """
            import os, shutil
            root = '/tmp/erp-analysis'
            if os.path.islink(root):
                raise RuntimeError('invalid forecast workspace')
            if os.path.exists(root):
                shutil.rmtree(root)
            os.makedirs(root, exist_ok=True)
            if os.listdir(root):
                raise RuntimeError('forecast workspace is not empty')
            print('__FORECAST_CLEAN__')
            """;
    private final PythonSandboxRuntime runtime;
    private final ArrayBlockingQueue<Slot> idle;
    private final AtomicBoolean closed = new AtomicBoolean();
    private final Object lifecycle = new Object();

    private static final class Slot {
        private PythonSandboxSession session;
        private String owner;
        private long generation;
        private boolean invalid;
    }

    /** 创建固定大小的池；容器在首次计算时按现有运行时懒加载。 */
    public PredictionSandboxPool(PythonSandboxRuntime runtime, int size) {
        if (runtime == null || size < 1) {
            throw new IllegalArgumentException("预测沙箱池配置无效");
        }
        this.runtime = runtime;
        this.idle = new ArrayBlockingQueue<>(size);
        for (int i = 0; i < size; i++) {
            idle.add(new Slot());
        }
    }

    /** 等待空闲沙箱；调用方必须最终关闭租约。 */
    public Lease borrow(Duration timeout) throws InterruptedException {
        if (timeout == null || timeout.isNegative() || closed.get()) {
            throw new IllegalStateException("预测沙箱池不可用");
        }
        Slot slot = idle.poll(timeout.toMillis(), TimeUnit.MILLISECONDS);
        if (slot == null) {
            throw new IllegalStateException("预测沙箱繁忙");
        }
        synchronized (slot) {
            if (closed.get()) {
                destroy(slot);
                throw new IllegalStateException("预测沙箱池已关闭");
            }
            try {
                if (slot.session == null || slot.session.isClosed()) {
                    destroy(slot);
                    slot.owner = "forecast-pool-" + UUID.randomUUID();
                    runtime.startTask(slot.owner);
                    slot.session = runtime.openSession(slot.owner);
                }
                slot.invalid = false;
                return new Lease(slot, ++slot.generation);
            } catch (RuntimeException error) {
                destroy(slot);
                synchronized (lifecycle) {
                    if (!closed.get()) {
                        idle.offer(slot);
                    }
                }
                throw error;
            }
        }
    }

    private void destroy(Slot slot) {
        try {
            if (slot.session != null) {
                slot.session.close();
            }
        } finally {
            slot.session = null;
            if (slot.owner != null) {
                runtime.finishTask(slot.owner);
                slot.owner = null;
            }
        }
    }

    /** 独占租约；迟到取消只影响仍属于该租约的容器。 */
    public final class Lease implements AutoCloseable {
        private final Slot slot;
        private final long generation;
        private boolean returned;

        private Lease(Slot slot, long generation) {
            this.slot = slot;
            this.generation = generation;
        }

        public PythonSandboxSession session() {
            synchronized (slot) {
                if (returned || slot.generation != generation || slot.invalid || closed.get()) {
                    throw new IllegalStateException("预测沙箱租约无效");
                }
                return slot.session;
            }
        }

        /** 超时或不可置信时立即取消当前租约；不会影响后续租约。 */
        public void cancel() {
            synchronized (slot) {
                if (!returned && slot.generation == generation && !slot.invalid) {
                    slot.invalid = true;
                    slot.session.cancel();
                }
            }
        }

        @Override
        public void close() {
            synchronized (slot) {
                if (returned || slot.generation != generation) {
                    return;
                }
                returned = true;
                try {
                    if (!slot.invalid && !closed.get() && !slot.session.isClosed()
                            && slot.session.runBootstrap(CLEAN).contains("__FORECAST_CLEAN__")) {
                        return;
                    }
                    if (!slot.invalid && !closed.get()) {
                        log.warn("预测沙箱清理验证失败，销毁当前容器");
                    }
                    destroy(slot);
                } catch (RuntimeException error) {
                    log.warn("预测沙箱清理失败，销毁当前容器 errorType={}", error.getClass().getName());
                    destroy(slot);
                } finally {
                    synchronized (lifecycle) {
                        if (closed.get()) {
                            destroy(slot);
                        } else {
                            idle.offer(slot);
                        }
                    }
                }
            }
        }
    }

    @Override
    public void close() {
        var drained = new ArrayList<Slot>();
        synchronized (lifecycle) {
            if (!closed.compareAndSet(false, true)) {
                return;
            }
            idle.drainTo(drained);
        }
        for (var slot : drained) {
            synchronized (slot) {
                destroy(slot);
            }
        }
    }
}
