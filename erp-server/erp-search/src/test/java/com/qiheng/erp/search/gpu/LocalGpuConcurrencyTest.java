package com.qiheng.erp.search.gpu;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 统一本地 GPU 并发闸门的排队、取消、超时、异常释放与重入行为。 */
class LocalGpuConcurrencyTest {

    @Test
    void sharedGateUsesConfiguredPermitsAndReturnsSameInstance() {
        assertThat(LocalGpuConcurrency.shared()).isSameAs(LocalGpuConcurrency.shared());
        assertThat(LocalGpuConcurrency.shared().availablePermits()).isGreaterThanOrEqualTo(0);
        assertThatThrownBy(() -> new LocalGpuConcurrency(0))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void queuedHostsAreServedInFairOrder() throws Exception {
        LocalGpuConcurrency gate = new LocalGpuConcurrency(1);
        List<Integer> order = Collections.synchronizedList(new ArrayList<>());
        ExecutorService pool = Executors.newFixedThreadPool(3);
        List<Future<?>> futures = new ArrayList<>();
        try (LocalGpuConcurrency.Lease lease = gate.acquire(1000)) {
            for (int index = 1; index <= 3; index++) {
                CountDownLatch started = new CountDownLatch(1);
                int value = index;
                futures.add(pool.submit(() -> {
                    started.countDown();
                    try (LocalGpuConcurrency.Lease ignored = gate.acquire(5000)) {
                        order.add(value);
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                }));
                assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
                Thread.sleep(80);
            }
            // 释放首个许可后排队顺序应为 1、2、3
        }
        for (Future<?> future : futures) {
            future.get(5, TimeUnit.SECONDS);
        }
        pool.shutdownNow();
        assertThat(order).containsExactly(1, 2, 3);
        assertThat(gate.availablePermits()).isEqualTo(1);
    }

    @Test
    void timeoutReturnsNullWithoutConsumingPermit() throws Exception {
        LocalGpuConcurrency gate = new LocalGpuConcurrency(1);
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try (LocalGpuConcurrency.Lease ignored = gate.acquire(100)) {
            Future<LocalGpuConcurrency.Lease> waiting = pool.submit(() -> gate.acquire(100));
            long started = System.nanoTime();
            assertThat(waiting.get(2, TimeUnit.SECONDS)).isNull();
            assertThat(TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started)).isGreaterThanOrEqualTo(80);
        } finally {
            pool.shutdownNow();
        }
        assertThat(gate.availablePermits()).isEqualTo(1);
    }

    @Test
    void interruptedWaitThrowsAndKeepsPermitAvailable() throws Exception {
        LocalGpuConcurrency gate = new LocalGpuConcurrency(1);
        try (LocalGpuConcurrency.Lease ignored = gate.acquire(100)) {
            AtomicBoolean interrupted = new AtomicBoolean();
            Thread waiter = new Thread(() -> {
                try {
                    gate.acquire(5000);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    interrupted.set(true);
                }
            });
            waiter.start();
            Thread.sleep(80);
            waiter.interrupt();
            waiter.join(3000);
            assertThat(interrupted).isTrue();
            assertThat(waiter.isAlive()).isFalse();
        }
        assertThat(gate.availablePermits()).isEqualTo(1);
    }

    @Test
    void reentrantAcquireOnSameThreadDoesNotDeadlockAndReleasesOnce() throws Exception {
        LocalGpuConcurrency gate = new LocalGpuConcurrency(1);
        try (LocalGpuConcurrency.Lease outer = gate.acquire(100)) {
            assertThat(gate.heldByCurrentThread()).isTrue();
            try (LocalGpuConcurrency.Lease inner = gate.acquire(100)) {
                assertThat(inner).isNotNull();
                assertThat(gate.heldByCurrentThread()).isTrue();
                assertThat(gate.availablePermits()).isZero();
            }
            assertThat(gate.heldByCurrentThread()).isTrue();
            assertThat(gate.availablePermits()).isZero();
        }
        assertThat(gate.heldByCurrentThread()).isFalse();
        assertThat(gate.availablePermits()).isEqualTo(1);
    }

    @Test
    void closingLeaseFromAnotherThreadReleasesPermit() throws Exception {
        LocalGpuConcurrency gate = new LocalGpuConcurrency(1);
        LocalGpuConcurrency.Lease lease = gate.acquire(100);
        Thread closer = new Thread(lease::close);
        closer.start();
        closer.join(2000);
        assertThat(gate.availablePermits()).isEqualTo(1);
        assertThat(gate.heldByCurrentThread()).isFalse();
        lease.close();
        assertThat(gate.availablePermits()).isEqualTo(1);
    }

    @Test
    void outOfOrderReentrantCloseReleasesPermitOnlyWhenLastHoldCloses() throws Exception {
        LocalGpuConcurrency gate = new LocalGpuConcurrency(1);
        LocalGpuConcurrency.Lease outer = gate.acquire(100);
        LocalGpuConcurrency.Lease inner = gate.acquire(100);
        outer.close();
        assertThat(gate.availablePermits()).isZero();
        inner.close();
        assertThat(gate.availablePermits()).isEqualTo(1);
        assertThat(gate.heldByCurrentThread()).isFalse();
    }

    @Test
    void closingLeaseTwiceIsIdempotent() throws Exception {
        LocalGpuConcurrency gate = new LocalGpuConcurrency(1);
        LocalGpuConcurrency.Lease lease = gate.acquire(100);
        lease.close();
        lease.close();
        assertThat(gate.availablePermits()).isEqualTo(1);
    }

    @Test
    void failureInsideLeaseReleasesPermit() throws Exception {
        LocalGpuConcurrency gate = new LocalGpuConcurrency(1);
        assertThatThrownBy(() -> {
            try (LocalGpuConcurrency.Lease ignored = gate.acquire(100)) {
                throw new IllegalStateException("boom");
            }
        }).isInstanceOf(IllegalStateException.class);
        assertThat(gate.availablePermits()).isEqualTo(1);
        try (LocalGpuConcurrency.Lease again = gate.acquire(100)) {
            assertThat(again).isNotNull();
        }
    }
}
