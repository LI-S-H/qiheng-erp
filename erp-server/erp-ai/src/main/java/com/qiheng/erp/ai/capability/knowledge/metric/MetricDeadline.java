package com.qiheng.erp.ai.capability.knowledge.metric;

import java.time.Duration;
import java.util.function.LongSupplier;

/**
 * 单次指标准备的单调时钟截止点；覆盖排队、授权、数据库、模型、ES、回表与收尾。
 */
public final class MetricDeadline {

    private final long startedNanos;
    private final long deadlineNanos;
    private final LongSupplier nanoClock;

    private MetricDeadline(long startedNanos, long deadlineNanos, LongSupplier nanoClock) {
        this.startedNanos = startedNanos;
        this.deadlineNanos = deadlineNanos;
        this.nanoClock = nanoClock;
    }

    public static MetricDeadline start(int timeoutMs) {
        return start(timeoutMs, System::nanoTime);
    }

    /** 允许测试注入可控单调时钟。 */
    public static MetricDeadline start(int timeoutMs, LongSupplier nanoClock) {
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
        return new MetricDeadline(now, deadline, nanoClock);
    }

    /** 从创建截止点开始累计的耗时。 */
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

    /** 为后续阶段预留一定毫秒，返回剩余可用于当前等待的时间。 */
    public long remainingMillisAfterReserve(long reserveMillis) {
        return Math.max(0L, remainingMillis() - Math.max(0L, reserveMillis));
    }
}
