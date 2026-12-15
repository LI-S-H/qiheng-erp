package com.qiheng.erp.ai.capability.python;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.*;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class PredictionSandboxPoolTest {
    @Test
    void shutdownDuringCleanupDestroysTheReturningSession() throws Exception {
        var runtime = mock(PythonSandboxRuntime.class);
        var session = mock(PythonSandboxSession.class);
        var cleaning = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        when(runtime.openSession(anyString())).thenReturn(session);
        when(session.runBootstrap(anyString())).thenAnswer(invocation -> {
            cleaning.countDown();
            if (!resume.await(5, TimeUnit.SECONDS)) throw new IllegalStateException("测试等待超时");
            return "__FORECAST_CLEAN__";
        });
        var pool = new PredictionSandboxPool(runtime, 1);
        var lease = pool.borrow(Duration.ofSeconds(1));
        try (var executor = Executors.newSingleThreadExecutor()) {
            var returning = executor.submit(lease::close);
            assertThat(cleaning.await(5, TimeUnit.SECONDS)).isTrue();
            pool.close();
            resume.countDown();
            returning.get(5, TimeUnit.SECONDS);
            verify(session).close();
        } finally {
            resume.countDown();
            pool.close();
        }
    }
    @Test
    void reusesOnlyAfterCleanupAndIgnoresLateCancel() throws Exception {
        var runtime = mock(PythonSandboxRuntime.class);
        var session = mock(PythonSandboxSession.class);
        when(runtime.openSession(anyString())).thenReturn(session);
        when(session.runBootstrap(anyString())).thenReturn("__FORECAST_CLEAN__");
        try (var pool = new PredictionSandboxPool(runtime, 1)) {
            var first = pool.borrow(Duration.ofSeconds(1));
            assertThatThrownBy(() -> pool.borrow(Duration.ZERO)).isInstanceOf(IllegalStateException.class);
            first.close();
            var second = pool.borrow(Duration.ofSeconds(1));
            first.cancel();
            verify(session, never()).cancel();
            assertThat(second.session()).isSameAs(session);
            second.close();
            verify(session, times(2)).runBootstrap(anyString());
        }
        verify(session).close();
    }

    @Test
    void destroysFailedCleanupAndCreatesReplacement() throws Exception {
        var runtime = mock(PythonSandboxRuntime.class);
        var firstSession = mock(PythonSandboxSession.class);
        var replacement = mock(PythonSandboxSession.class);
        when(runtime.openSession(anyString())).thenReturn(firstSession, replacement);
        when(firstSession.runBootstrap(anyString())).thenThrow(new IllegalStateException("clean failed"));
        when(replacement.runBootstrap(anyString())).thenReturn("__FORECAST_CLEAN__");
        try (var pool = new PredictionSandboxPool(runtime, 1)) {
            pool.borrow(Duration.ofSeconds(1)).close();
            verify(firstSession).close();
            var next = pool.borrow(Duration.ofSeconds(1));
            assertThat(next.session()).isSameAs(replacement);
            next.close();
        }
    }

    @Test
    void poolShutdownDestroysActiveLeaseWhenReturned() throws Exception {
        var runtime = mock(PythonSandboxRuntime.class);
        var session = mock(PythonSandboxSession.class);
        when(runtime.openSession(anyString())).thenReturn(session);
        var pool = new PredictionSandboxPool(runtime, 1);
        var active = pool.borrow(Duration.ofSeconds(1));
        pool.close();
        verify(session, never()).close();
        active.close();
        verify(session).close();
        verify(session, never()).runBootstrap(anyString());
    }

    @Test
    void missingCleanupMarkerDestroysContainer() throws Exception {
        var runtime = mock(PythonSandboxRuntime.class);
        var session = mock(PythonSandboxSession.class);
        when(runtime.openSession(anyString())).thenReturn(session);
        when(session.runBootstrap(anyString())).thenReturn("unexpected response");
        try (var pool = new PredictionSandboxPool(runtime, 1)) {
            pool.borrow(Duration.ofSeconds(1)).close();
            verify(session).close();
        }
    }

    @Test
    void twoLeasesAreExclusiveAndCancelledLeaseIsNotReused() throws Exception {
        var runtime = mock(PythonSandboxRuntime.class);
        var first = mock(PythonSandboxSession.class);
        var second = mock(PythonSandboxSession.class);
        var third = mock(PythonSandboxSession.class);
        when(runtime.openSession(anyString())).thenReturn(first, second, third);
        when(second.runBootstrap(anyString())).thenReturn("__FORECAST_CLEAN__");
        when(third.runBootstrap(anyString())).thenReturn("__FORECAST_CLEAN__");
        try (var pool = new PredictionSandboxPool(runtime, 2)) {
            var a = pool.borrow(Duration.ofSeconds(1));
            var b = pool.borrow(Duration.ofSeconds(1));
            assertThat(a.session()).isNotSameAs(b.session());
            assertThatThrownBy(() -> pool.borrow(Duration.ZERO)).isInstanceOf(IllegalStateException.class);
            a.cancel();
            a.close();
            verify(first).cancel();
            verify(first).close();
            var c = pool.borrow(Duration.ofSeconds(1));
            assertThat(c.session()).isSameAs(third);
            b.close();
            c.close();
        }
    }
}
