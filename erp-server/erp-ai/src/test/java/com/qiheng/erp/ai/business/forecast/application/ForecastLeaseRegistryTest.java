package com.qiheng.erp.ai.business.forecast.application;

import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.*;

import com.qiheng.erp.ai.capability.python.PredictionSandboxPool;
import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class ForecastLeaseRegistryTest {
    @Test
    void cancellationDuringBorrowReleasesTheLateLease() throws Exception {
        var pool = mock(PredictionSandboxPool.class);
        var lease = mock(PredictionSandboxPool.Lease.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(pool.borrow(any())).thenAnswer(call -> {
            entered.countDown();
            if (!release.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("测试等待超时");
            return lease;
        });
        var registry = new ForecastLeaseRegistry(pool);
        registry.register("one");
        try (var executor = Executors.newSingleThreadExecutor()) {
            var pending = executor.submit(() -> registry.borrow("one", Duration.ofSeconds(5)));
            if (!entered.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("未开始借用");
            registry.cancel("one");
            release.countDown();
            assertThatThrownBy(() -> pending.get(5, TimeUnit.SECONDS)).hasCauseInstanceOf(IllegalStateException.class);
            verify(lease).close();
        } finally {
            release.countDown();
            registry.finish("one");
        }
    }
    @Test
    void cancelledBeforeBorrowDoesNotAcquireSandbox() throws Exception {
        var pool = mock(PredictionSandboxPool.class);
        var registry = new ForecastLeaseRegistry(pool);
        registry.register("one");
        registry.cancel("one");
        assertThatThrownBy(() -> registry.borrow("one", Duration.ZERO)).isInstanceOf(IllegalStateException.class);
        verify(pool, never()).borrow(any());
    }

    @Test
    void lateCancelCannotCancelLeaseOfDifferentTask() throws Exception {
        var pool = mock(PredictionSandboxPool.class);
        var first = mock(PredictionSandboxPool.Lease.class);
        var second = mock(PredictionSandboxPool.Lease.class);
        when(pool.borrow(any())).thenReturn(first, second);
        var registry = new ForecastLeaseRegistry(pool);
        registry.register("one");
        registry.borrow("one", Duration.ZERO);
        registry.finish("one");
        registry.register("two");
        registry.borrow("two", Duration.ZERO);
        registry.cancel("one");
        verify(second, never()).cancel();
        registry.finish("two");
    }
}
