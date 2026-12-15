package com.qiheng.erp.ai.agent.analysis;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.ai.capability.python.AnalysisSandboxBusyException;
import com.qiheng.erp.ai.capability.python.AnalysisSandboxPool;
import com.qiheng.erp.ai.capability.python.AnalysisSandboxUnavailableException;
import com.qiheng.erp.ai.capability.python.PythonSandboxRuntime;
import com.qiheng.erp.ai.capability.python.PythonSandboxSession;
import org.junit.jupiter.api.Test;

class AnalysisTaskContextTest {
    private final PythonSandboxRuntime runtime = mock(PythonSandboxRuntime.class);
    private final AnalysisSandboxPool pool = mock(AnalysisSandboxPool.class);
    private final AgentToolContext identity = new AgentToolContext(10, 20);

    @Test
    void borrowsOnlyWhenSandboxIsFirstNeededAndReusesLease() throws Exception {
        var lease = mock(AnalysisSandboxPool.Lease.class);
        var session = mock(PythonSandboxSession.class);
        when(pool.borrow(any())).thenReturn(lease);
        when(lease.session()).thenReturn(session);
        try (var task = new AnalysisTaskContext(identity, "task-1", runtime, pool)) {
            verify(pool, never()).borrow(any());
            assertThat(task.sandbox()).isSameAs(session);
            assertThat(task.sandbox()).isSameAs(session);
            verify(pool, times(1)).borrow(any());
        }
        verify(lease).close();
        verify(runtime).finishTask("task-1");
    }

    @Test
    void busyBorrowBecomesClearFailureAndDoesNotCloseAnything() throws Exception {
        when(pool.borrow(any())).thenThrow(new AnalysisSandboxBusyException("busy"));
        try (var task = new AnalysisTaskContext(identity, "task-1", runtime, pool)) {
            assertThatThrownBy(task::sandbox).isInstanceOf(AnalysisSandboxBusyException.class);
        }
    }

    @Test
    void unavailableLeaseIsClosedAndNextCallBorrowsAgain() throws Exception {
        var first = mock(AnalysisSandboxPool.Lease.class);
        var second = mock(AnalysisSandboxPool.Lease.class);
        var firstSession = mock(PythonSandboxSession.class);
        var secondSession = mock(PythonSandboxSession.class);
        when(pool.borrow(any())).thenReturn(first, second);
        when(first.session()).thenReturn(firstSession);
        when(second.session()).thenReturn(secondSession);
        try (var task = new AnalysisTaskContext(identity, "task-1", runtime, pool)) {
            assertThat(task.sandbox()).isSameAs(firstSession);
            task.invalidateSandbox();
            verify(first).cancel();
            verify(first).close();
            assertThat(task.sandbox()).isSameAs(secondSession);
        }
        verify(second).close();
    }

    @Test
    void closedSessionTriggersNewLeaseWithoutReusingOldOne() throws Exception {
        var first = mock(AnalysisSandboxPool.Lease.class);
        var second = mock(AnalysisSandboxPool.Lease.class);
        var firstSession = mock(PythonSandboxSession.class);
        var secondSession = mock(PythonSandboxSession.class);
        when(pool.borrow(any())).thenReturn(first, second);
        when(first.session()).thenReturn(firstSession);
        when(second.session()).thenReturn(secondSession);
        when(firstSession.isClosed()).thenReturn(true);
        try (var task = new AnalysisTaskContext(identity, "task-1", runtime, pool)) {
            assertThat(task.sandbox()).isSameAs(firstSession);
            assertThat(task.sandbox()).isSameAs(secondSession);
            verify(first).close();
        }
        verify(second).close();
    }

    @Test
    void reportsSandboxRecreatedOnlyAfterLoss() throws Exception {
        var first = mock(AnalysisSandboxPool.Lease.class);
        var second = mock(AnalysisSandboxPool.Lease.class);
        var firstSession = mock(PythonSandboxSession.class);
        var secondSession = mock(PythonSandboxSession.class);
        when(pool.borrow(any())).thenReturn(first, second);
        when(first.session()).thenReturn(firstSession);
        when(second.session()).thenReturn(secondSession);
        try (var task = new AnalysisTaskContext(identity, "task-1", runtime, pool)) {
            task.sandbox();
            assertThat(task.sandboxRecreated()).isFalse();
            task.invalidateSandbox();
            task.sandbox();
            assertThat(task.sandboxRecreated()).isTrue();
        }
    }

    @Test
    void fallbackConstructorStillCreatesSessionLazilyForCompatibilityTests() {
        var session = mock(PythonSandboxSession.class);
        when(runtime.openSession("task-1")).thenReturn(session);
        try (var task = new AnalysisTaskContext(identity, "task-1", runtime)) {
            assertThat(task.usesAnalysisPool()).isFalse();
            assertThat(task.sandbox()).isSameAs(session);
            assertThat(task.sandbox()).isSameAs(session);
            verify(runtime, times(1)).openSession("task-1");
        }
        verify(session).close();
    }
}