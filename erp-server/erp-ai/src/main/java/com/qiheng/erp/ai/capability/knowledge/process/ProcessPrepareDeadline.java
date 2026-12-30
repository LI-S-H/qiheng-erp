package com.qiheng.erp.ai.capability.knowledge.process;

import java.time.Duration;
import java.util.function.LongSupplier;

/** 单次操作流程前置增强的整体预算截止点：覆盖会话状态复核、模型排队/判断改写、检索、向量与 MySQL 回查。 */
public final class ProcessPrepareDeadline {

    private final long startedNanos;
    private final long deadlineNanos;
    private final LongSupplier nanoClock;

    private ProcessPrepareDeadline(long startedNanos, long deadlineNanos, LongSupplier nanoClock) {
        this.startedNanos = startedNanos;
        this.deadlineNanos = deadlineNanos;
        this.nanoClock = nanoClock;
    }

    public static ProcessPrepareDeadline start(int timeoutMs) {
        return start(timeoutMs, System::nanoTime);
    }

    public static ProcessPrepareDeadline start(int timeoutMs, LongSupplier nanoClock) {
        long bounded = Math.max(1, timeoutMs);
        long now = nanoClock.getAsLong();
        long durationNanos;
        try {
            durationNanos = Math.multiplyExact(bounded, 1_000_000L);
        } catch (ArithmeticException overflow) {
            durationNanos = Long.MAX_VALUE / 4;
        }
        long deadline;
        try {
            deadline = Math.addExact(now, durationNanos);
        } catch (ArithmeticException overflow) {
            deadline = Long.MAX_VALUE;
        }
        return new ProcessPrepareDeadline(now, deadline, nanoClock);
    }

    public long elapsedMillis() {
        return Math.max(0L, (nanoClock.getAsLong() - startedNanos) / 1_000_000L);
    }

    public long remainingNanos() {
        return Math.max(0L, deadlineNanos - nanoClock.getAsLong());
    }

    public long remainingMillis() {
        return Math.max(0L, (remainingNanos() + 999_999L) / 1_000_000L);
    }

    public Duration remainingDuration() {
        return Duration.ofNanos(remainingNanos());
    }

    public boolean expired() {
        return remainingNanos() <= 0L;
    }
}
