package com.qiheng.erp.ai.business.forecast.application;

import com.qiheng.erp.ai.capability.python.PredictionSandboxPool;
import java.time.Duration;
import java.util.HashMap;
import java.util.Map;

/** 关联单次预测和沙箱租约，使超时取消不会影响后续租用者。 */
final class ForecastLeaseRegistry {
    private final PredictionSandboxPool pool;
    private final Map<String, State> tasks = new HashMap<>();

    private static final class State {
        private boolean cancelled;
        private PredictionSandboxPool.Lease lease;
    }

    ForecastLeaseRegistry(PredictionSandboxPool pool) { this.pool = pool; }

    synchronized void register(String id) {
        if (tasks.putIfAbsent(id, new State()) != null) throw new IllegalArgumentException("预测任务重复登记");
    }

    synchronized boolean contains(String id) { return tasks.containsKey(id); }

    PredictionSandboxPool.Lease borrow(String id, Duration timeout) throws InterruptedException {
        State state;
        synchronized (this) {
            state = tasks.get(id);
            if (state == null || state.cancelled) throw new IllegalStateException("预测任务已取消");
        }
        var lease = pool.borrow(timeout);
        boolean cancelled;
        synchronized (this) {
            cancelled = tasks.get(id) != state || state.cancelled;
            if (!cancelled) {
                state.lease = lease;
            }
        }
        if (cancelled) {
            lease.cancel();
            lease.close();
            throw new IllegalStateException("预测任务已取消");
        }
        return lease;
    }

    void cancel(String id) {
        PredictionSandboxPool.Lease lease = null;
        synchronized (this) {
            var state = tasks.get(id);
            if (state != null) {
                state.cancelled = true;
                lease = state.lease;
            }
        }
        if (lease != null) lease.cancel();
    }

    void finish(String id) {
        State state;
        synchronized (this) { state = tasks.remove(id); }
        if (state != null && state.lease != null) state.lease.close();
    }
}
