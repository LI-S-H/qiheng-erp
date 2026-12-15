package com.qiheng.erp.ai.capability.python;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

class AnalysisSandboxPoolTest {
    @Test
    void borrowsOneContainerAndReusesItAfterCleanup() throws Exception {
        var runtime = mock(PythonSandboxRuntime.class);
        var session = mock(PythonSandboxSession.class);
        when(runtime.openSession(anyString())).thenReturn(session);
        when(session.runBootstrap(anyString(), anyInt(), anyLong())).thenReturn(AnalysisSandboxLayout.OK_MARKER);
        try (var pool = new AnalysisSandboxPool(runtime, 1)) {
            var first = pool.borrow(Duration.ofSeconds(1));
            assertThat(first.recreated()).isTrue();
            first.close();
            var second = pool.borrow(Duration.ofSeconds(1));
            assertThat(second.recreated()).isFalse();
            assertThat(second.session()).isSameAs(session);
            second.close();
        }
        verify(runtime).startTask(anyString());
        verify(runtime).finishTask(anyString());
        verify(session).close();
        verify(session, times(4)).runBootstrap(anyString(), anyInt(), anyLong());
    }

    @Test
    void thirdTaskWaitsUntilOneOfTwoLeasesIsReturned() throws Exception {
        var runtime = mock(PythonSandboxRuntime.class);
        var first = mock(PythonSandboxSession.class);
        var second = mock(PythonSandboxSession.class);
        when(runtime.openSession(anyString())).thenReturn(first, second);
        when(first.runBootstrap(anyString(), anyInt(), anyLong())).thenReturn(AnalysisSandboxLayout.OK_MARKER);
        when(second.runBootstrap(anyString(), anyInt(), anyLong())).thenReturn(AnalysisSandboxLayout.OK_MARKER);
        try (var pool = new AnalysisSandboxPool(runtime, 2)) {
            var a = pool.borrow(Duration.ofSeconds(1));
            var b = pool.borrow(Duration.ofSeconds(1));
            assertThatThrownBy(() -> pool.borrow(Duration.ZERO)).isInstanceOf(AnalysisSandboxBusyException.class);
            a.close();
            var c = pool.borrow(Duration.ofSeconds(1));
            assertThat(c.session()).isSameAs(first);
            b.close();
            c.close();
        }
    }

    @Test
    void cleanupFailureDestroysContainerAndRebuildsCapacity() throws Exception {
        var runtime = mock(PythonSandboxRuntime.class);
        var first = mock(PythonSandboxSession.class);
        var replacement = mock(PythonSandboxSession.class);
        var rebuilt = new java.util.concurrent.CountDownLatch(1);
        when(runtime.openSession(anyString())).thenReturn(first, replacement);
        when(first.runBootstrap(anyString(), anyInt(), anyLong()))
                .thenReturn(AnalysisSandboxLayout.OK_MARKER, "cleanup failed");
        when(replacement.runBootstrap(anyString(), anyInt(), anyLong())).thenAnswer(invocation -> {
            rebuilt.countDown();
            return AnalysisSandboxLayout.OK_MARKER;
        });
        try (var pool = new AnalysisSandboxPool(runtime, 1)) {
            pool.borrow(Duration.ofSeconds(1)).close();
            assertThat(rebuilt.await(10, TimeUnit.SECONDS)).isTrue();
            var next = pool.borrow(Duration.ofSeconds(1));
            assertThat(next.session()).isSameAs(replacement);
            next.close();
        }
        verify(runtime, times(2)).openSession(anyString());
        verify(first).close();
    }

    @Test
    void cancelledLeaseIsNotReusedAndLateLeaseDoesNotAffectReplacement() throws Exception {
        var runtime = mock(PythonSandboxRuntime.class);
        var first = mock(PythonSandboxSession.class);
        var replacement = mock(PythonSandboxSession.class);
        when(runtime.openSession(anyString())).thenReturn(first, replacement);
        when(first.runBootstrap(anyString(), anyInt(), anyLong())).thenReturn(AnalysisSandboxLayout.OK_MARKER);
        when(replacement.runBootstrap(anyString(), anyInt(), anyLong())).thenReturn(AnalysisSandboxLayout.OK_MARKER);
        try (var pool = new AnalysisSandboxPool(runtime, 1)) {
            var old = pool.borrow(Duration.ofSeconds(1));
            old.cancel();
            old.close();
            verify(first).cancel();
            verify(first).close();
            var next = pool.borrow(Duration.ofSeconds(1));
            assertThat(next.session()).isSameAs(replacement);
            old.cancel();
            assertThat(next.session()).isSameAs(replacement);
            next.close();
        }
    }

    @Test
    void deadlineBeforeDestructiveCleanupKeepsHealthySlot() throws Exception {
        var runtime = mock(PythonSandboxRuntime.class);
        var session = mock(PythonSandboxSession.class);
        when(runtime.openSession(anyString())).thenReturn(session);
        when(session.runBootstrap(anyString(), anyInt(), anyLong())).thenReturn(AnalysisSandboxLayout.OK_MARKER);
        try (var pool = new AnalysisSandboxPool(runtime, 1)) {
            var first = pool.borrow(Duration.ofSeconds(1));
            first.close();
            assertThatThrownBy(() -> pool.borrow(Duration.ZERO)).isInstanceOf(AnalysisSandboxBusyException.class);
            verify(session, never()).close();
            var next = pool.borrow(Duration.ofSeconds(1));
            assertThat(next.session()).isSameAs(session);
            next.close();
        }
    }

    @Test
    void closeDestroysIdleContainersAndActiveLeaseOnReturn() throws Exception {
        var runtime = mock(PythonSandboxRuntime.class);
        var first = mock(PythonSandboxSession.class);
        var second = mock(PythonSandboxSession.class);
        when(runtime.openSession(anyString())).thenReturn(first, second);
        when(first.runBootstrap(anyString(), anyInt(), anyLong())).thenReturn(AnalysisSandboxLayout.OK_MARKER);
        when(second.runBootstrap(anyString(), anyInt(), anyLong())).thenReturn(AnalysisSandboxLayout.OK_MARKER);
        var pool = new AnalysisSandboxPool(runtime, 2);
        var idle = pool.borrow(Duration.ofSeconds(1));
        idle.close();
        var active = pool.borrow(Duration.ofSeconds(1));
        pool.close();
        verify(first).close();
        verify(second).close();
        active.close();
        assertThatThrownBy(() -> pool.borrow(Duration.ZERO)).isInstanceOf(AnalysisSandboxUnavailableException.class);
    }

    @Test
    void interruptedWaitDoesNotLeakSlot() throws Exception {
        var runtime = mock(PythonSandboxRuntime.class);
        var session = mock(PythonSandboxSession.class);
        when(runtime.openSession(anyString())).thenReturn(session);
        when(session.runBootstrap(anyString(), anyInt(), anyLong())).thenReturn(AnalysisSandboxLayout.OK_MARKER);
        try (var pool = new AnalysisSandboxPool(runtime, 1);
             var executor = Executors.newSingleThreadExecutor()) {
            var lease = pool.borrow(Duration.ofSeconds(1));
            var waiting = executor.submit(() -> pool.borrow(Duration.ofSeconds(10)));
            Thread.sleep(100);
            waiting.cancel(true);
            lease.close();
            assertThatThrownBy(waiting::get).isInstanceOf(java.util.concurrent.CancellationException.class);
            var next = pool.borrow(Duration.ofSeconds(1));
            assertThat(next.session()).isSameAs(session);
            next.close();
        }
    }
}