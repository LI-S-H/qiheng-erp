package com.qiheng.erp.ai.capability.python;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.qiheng.erp.ai.agent.analysis.AnalysisTaskContext;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.ai.capability.python.AnalysisResultStore;
import com.qiheng.erp.ai.capability.python.AnalysisSandboxBusyException;
import com.qiheng.erp.ai.capability.python.AnalysisSandboxPool;
import com.qiheng.erp.ai.capability.python.AnalysisSandboxUnavailableException;
import com.qiheng.erp.ai.capability.python.PythonExecutionResult;
import com.qiheng.erp.ai.capability.python.PythonSandboxRuntime;
import com.qiheng.erp.ai.capability.python.PythonSandboxSession;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.model.ToolContext;

class PythonAnalysisToolPoolTest {
    private final PythonSandboxRuntime runtime = mock(PythonSandboxRuntime.class);
    private final AnalysisSandboxPool pool = mock(AnalysisSandboxPool.class);
    private final PythonSandboxSession session = mock(PythonSandboxSession.class);
    private final PythonDatasetPreparer preparer = mock(PythonDatasetPreparer.class);
    private final AnalysisResultStore results = mock(AnalysisResultStore.class);
    private final PythonAnalysisTool tool = new PythonAnalysisTool(preparer, results);
    private final AgentToolContext identity = new AgentToolContext(10, 20);

    @Test
    void prepareWithoutDatasetsDoesNotBorrowSandbox() throws Exception {
        var context = context("task-empty");
        var response = tool.prepareAnalysisData(List.of(), context);
        assertThat(response.get("status")).isEqualTo("SUCCESS");
        verify(pool, never()).borrow(any());
    }

    @Test
    void busyPoolBecomesSandboxBusyToolResult() throws Exception {
        var context = context("task-busy");
        when(pool.borrow(any())).thenThrow(new AnalysisSandboxBusyException("busy"));
        var prepared = tool.prepareAnalysisData(List.of("ds_1"), context);
        assertThat(prepared.get("status")).isEqualTo("FAILED");
        assertThat(prepared.get("errorType")).isEqualTo("SANDBOX_BUSY");
        var executed = tool.executePython("print('x')", List.of(), false, null, null, context);
        assertThat(executed.get("status")).isEqualTo("FAILED");
        assertThat(executed.get("errorType")).isEqualTo("SANDBOX_BUSY");
    }

    @Test
    void missingDatasetIdsIsTreatedAsEmpty() throws Exception {
        var context = context("task-null-datasets");
        when(session.listArtifacts(anyString())).thenReturn(List.of());
        when(session.executeAnalysis(anyString(), anyInt(), anyInt())).thenReturn(
                new PythonExecutionResult(true, "ok", "", 2, false, "output", null));
        var response = tool.executePython("print('ok')", null, false, null, null, context);
        assertThat(response.get("status")).isEqualTo("SUCCESS");
    }

    @Test
    void partialPrepareFailureClearsStateAndInvalidatesSandbox() throws Exception {
        var context = context("task-prepare-failure");
        var task = task(context);
        var lease = currentLease(context);
        when(preparer.prepare(session, identity, "ds_1")).thenThrow(new java.io.IOException("write interrupted"));
        var response = tool.prepareAnalysisData(List.of("ds_1"), context);
        assertThat(response.get("status")).isEqualTo("FAILED");
        assertThat(response.get("errorType")).isEqualTo("DATA_PREPARE_FAILED");
        assertThat(task.preparedDatasets()).isEmpty();
        verify(lease).cancel();
        verify(lease).close();
    }

    @Test
    void reprepareFailureClearsStateAndInvalidatesSandbox() throws Exception {
        var context = context("task-reprepare-failure");
        var task = task(context);
        task.preparedDatasets().put("ds_1", Map.of("datasetId", "ds_1", "filePath", "/tmp/erp-analysis/input/ds_1.jsonl"));
        var lease = currentLease(context);
        when(preparer.inputFileName("ds_1")).thenReturn("ds_1.jsonl");
        when(session.hasInput("ds_1.jsonl")).thenReturn(false);
        when(preparer.prepare(session, identity, "ds_1")).thenThrow(new java.io.IOException("write interrupted"));
        var response = tool.executePython("print('x')", List.of("ds_1"), false, null, null, context);
        assertThat(response.get("status")).isEqualTo("FAILED");
        assertThat(response.get("errorType")).isEqualTo("DATA_PREPARE_FAILED");
        assertThat(task.preparedDatasets()).isEmpty();
        verify(lease).cancel();
        verify(lease).close();
    }

    @Test
    void cleanupUnconfirmedInvalidatesEvenWhenPythonReportedError() throws Exception {
        var context = context("task-cleanup-unconfirmed");
        var lease = currentLease(context);
        when(session.executeAnalysis(anyString(), anyInt(), anyInt())).thenReturn(
                new PythonExecutionResult(false, "", "ValueError: bad", 0, false, "output", "CLEANUP_UNCONFIRMED"));
        var response = tool.executePython("print('x')", List.of(), false, null, null, context);
        assertThat(response.get("status")).isEqualTo("FAILED");
        assertThat(response.get("errorType")).isEqualTo("CLEANUP_UNCONFIRMED");
        assertThat((String) response.get("stderr")).contains("ValueError");
        verify(lease).cancel();
        verify(lease).close();
    }

    @Test
    void autoRepreparesKnownDatasetAndReportsIt() throws Exception {
        var context = context("task-reprepare");
        var task = task(context);
        task.preparedDatasets().put("ds_1", Map.of("datasetId", "ds_1", "filePath", "/tmp/erp-analysis/input/ds_1.jsonl"));
        when(preparer.inputFileName("ds_1")).thenReturn("ds_1.jsonl");
        when(session.hasInput("ds_1.jsonl")).thenReturn(false);
        when(preparer.prepare(session, identity, "ds_1"))
                .thenReturn(Map.of("datasetId", "ds_1", "filePath", "/tmp/erp-analysis/input/ds_1.jsonl"));
        when(session.listArtifacts(anyString())).thenReturn(List.of());
        when(session.executeAnalysis(anyString(), anyInt(), anyInt())).thenReturn(
                new PythonExecutionResult(true, "ok", "", 2, false, "output", null));

        var response = tool.executePython("print('ok')", List.of("ds_1"), false, null, null, context);

        assertThat(response.get("status")).isEqualTo("SUCCESS");
        assertThat(response.get("reprepared")).isEqualTo(List.of("ds_1"));
        assertThat((String) response.get("message")).contains("已重新准备");
        verify(preparer).prepare(session, identity, "ds_1");
    }

    @Test
    void timeoutInvalidatesLeaseAndDoesNotSaveFiles() throws Exception {
        var context = context("task-timeout");
        var lease = currentLease(context);
        when(session.executeAnalysis(anyString(), anyInt(), anyInt())).thenReturn(
                new PythonExecutionResult(false, "", "", 0, false, "output", "TIMEOUT"));

        var response = tool.executePython("print('slow')", List.of(), false, null, null, context);

        assertThat(response.get("status")).isEqualTo("FAILED");
        assertThat(response.get("errorType")).isEqualTo("TIMEOUT");
        assertThat((String) response.get("message")).contains("正在销毁并补回");
        verify(lease).cancel();
        verify(lease).close();
    }

    @Test
    void unavailablePoolBecomesUnavailableToolResult() throws Exception {
        var context = context("task-down");
        when(pool.borrow(any())).thenThrow(new AnalysisSandboxUnavailableException("down"));
        var response = tool.executePython("print('x')", List.of(), false, null, null, context);
        assertThat(response.get("status")).isEqualTo("FAILED");
        assertThat(response.get("errorType")).isEqualTo("SANDBOX_UNAVAILABLE");
        assertThat((String) response.get("message")).contains("已保存到服务端的结果不受影响");
    }

    private ToolContext context(String taskId) throws Exception {
        var lease = mock(AnalysisSandboxPool.Lease.class);
        when(pool.borrow(any())).thenReturn(lease);
        when(lease.session()).thenReturn(session);
        var task = new AnalysisTaskContext(identity, taskId, runtime, pool);
        return new ToolContext(Map.of(PythonTaskContext.CONTEXT_KEY, task));
    }

    private AnalysisTaskContext task(ToolContext context) {
        return (AnalysisTaskContext) context.getContext()
                .get(PythonTaskContext.CONTEXT_KEY);
    }

    private AnalysisSandboxPool.Lease currentLease(ToolContext context) throws Exception {
        var task = task(context);
        task.sandbox();
        var field = AnalysisTaskContext.class.getDeclaredField("lease");
        field.setAccessible(true);
        return (AnalysisSandboxPool.Lease) field.get(task);
    }
}