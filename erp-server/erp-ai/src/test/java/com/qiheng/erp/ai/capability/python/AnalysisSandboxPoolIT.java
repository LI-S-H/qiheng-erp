package com.qiheng.erp.ai.capability.python;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.agent.analysis.AnalysisTaskContext;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import com.qiheng.erp.ai.capability.dataset.DatasetManager;
import com.qiheng.erp.ai.capability.python.AnalysisResultStore;
import com.qiheng.erp.ai.capability.python.PythonAnalysisTool;
import com.qiheng.erp.ai.capability.python.PythonDatasetPreparer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.chat.model.ToolContext;

/** 手动启用：验证分析池复用、数据隔离、超时销毁和主动补回。 */
@EnabledIfEnvironmentVariable(named = "ERP_ANALYSIS_POOL_IT", matches = "true")
class AnalysisSandboxPoolIT {
    @Test
    void reusesCleanSlotButDoesNotLeakTaskFilesBetweenSlots() throws Exception {
        try (var runtime = new PythonSandboxRuntime(new ObjectMapper(), "erp-ai-sandbox:local");
             var pool = new AnalysisSandboxPool(runtime, 2)) {
            var first = pool.borrow(Duration.ofSeconds(60));
            var second = pool.borrow(Duration.ofSeconds(60));
            assertThat(first.session()).isNotSameAs(second.session());

            first.session().writeFile("first.txt", "FIRST".getBytes(StandardCharsets.UTF_8));
            var firstRun = first.session().executeAnalysis("""
                    import os
                    with open('/tmp/erp-analysis/input/first.txt') as source:
                        value = source.read()
                    os.makedirs('/tmp/erp-analysis/output', exist_ok=True)
                    with open('/tmp/erp-analysis/output/private.txt', 'w') as target:
                        target.write(value)
                    with open('/tmp/analysis-outside.txt', 'w') as target:
                        target.write('leak')
                    print(value)
                    """, 30, 1024);
            assertThat(firstRun.success()).as(firstRun.stderr()).isTrue();
            assertThat(second.session().listArtifacts(PythonSandboxSession.OUTPUT_DIRECTORY)).isEmpty();
            assertThat(second.session().hasInput("first.txt")).isFalse();

            first.close();
            var reused = pool.borrow(Duration.ofSeconds(60));
            assertThat(reused.recreated()).isFalse();
            assertThat(reused.session().hasInput("first.txt")).isFalse();
            assertThat(reused.session().listArtifacts(PythonSandboxSession.OUTPUT_DIRECTORY)).isEmpty();
            var outsideClean = reused.session().executeAnalysis("""
                    import os
                    print('OUTSIDE_EXISTS', os.path.exists('/tmp/analysis-outside.txt'))
                    """, 30, 1024);
            assertThat(outsideClean.success()).as(outsideClean.stderr()).isTrue();
            assertThat(outsideClean.stdout()).contains("OUTSIDE_EXISTS False");
            reused.close();
            second.close();
        }
    }

    @Test
    void analysisToolUsesPoolAndClosesContext() throws Exception {
        try (var runtime = new PythonSandboxRuntime(new ObjectMapper(), "erp-ai-sandbox:local");
             var pool = new AnalysisSandboxPool(runtime, 1)) {
            var tool = new PythonAnalysisTool(new PythonDatasetPreparer(mock(DatasetManager.class)),
                    mock(AnalysisResultStore.class));
            var identity = new AgentToolContext(10, 20);
            var task = new AnalysisTaskContext(identity, "tool-task", runtime, pool);
            var context = new ToolContext(Map.of(PythonTaskContext.CONTEXT_KEY, task));
            try {
                var response = tool.executePython("print('TOOL')", List.of(), false, null, null, context);
                assertThat(response.get("status")).isEqualTo("SUCCESS");
                assertThat((String) ((Map<?, ?>) response.get("textOutput")).get("content")).contains("TOOL");
            } finally {
                task.close();
            }
        }
    }

    @Test
    void analysisUserCanReadPreparedDataWriteArtifactsAndUseLibraries() throws Exception {
        try (var runtime = new PythonSandboxRuntime(new ObjectMapper(), "erp-ai-sandbox:local");
             var pool = new AnalysisSandboxPool(runtime, 1)) {
            var lease = pool.borrow(Duration.ofSeconds(60));
            lease.session().writeFile("data.csv", "value\n2\n3\n".getBytes(StandardCharsets.UTF_8));
            var execution = lease.session().executeAnalysis("""
                    import os, pwd
                    import numpy, pandas, lightgbm
                    user = pwd.getpwuid(os.getuid()).pw_name
                    frame = pandas.read_csv('/tmp/erp-analysis/input/data.csv')
                    os.makedirs('/tmp/erp-analysis/output', exist_ok=True)
                    with open('/tmp/erp-analysis/output/result.txt', 'w') as target:
                        target.write(user + ':' + str(int(frame['value'].sum())))
                    print(user + ':' + str(int(frame['value'].sum())) + ':' + lightgbm.__version__)
                    """, 120, 1024);
            assertThat(execution.success()).as(execution.stderr()).isTrue();
            assertThat(execution.stdout()).contains("analysis:5:");
            assertThat(lease.session().listArtifacts(PythonSandboxSession.OUTPUT_DIRECTORY))
                    .extracting(PythonSandboxSession.SandboxArtifact::name)
                    .contains("result.txt");
            lease.close();
        }
    }

    @Test
    void timeoutDestroysContainerAndRebuildsReplacement() throws Exception {
        try (var runtime = new PythonSandboxRuntime(new ObjectMapper(), "erp-ai-sandbox:local");
             var pool = new AnalysisSandboxPool(runtime, 1)) {
            var first = pool.borrow(Duration.ofSeconds(60));
            var firstSession = first.session();
            var timeout = firstSession.executeAnalysis("""
                    import os, time
                    pid = os.fork()
                    if pid == 0:
                        os.setsid()
                        time.sleep(60)
                    else:
                        time.sleep(60)
                    """, 2, 1024);
            assertThat(timeout.success()).isFalse();
            assertThat(timeout.errorType()).isEqualTo("TIMEOUT");
            first.cancel();
            first.close();

            var replacement = pool.borrow(Duration.ofSeconds(60));
            assertThat(replacement.recreated()).isTrue();
            assertThat(replacement.session()).isNotSameAs(firstSession);
            var check = replacement.session().executeAnalysis("print('RECOVERED')", 30, 1024);
            assertThat(check.success()).as(check.stderr()).isTrue();
            assertThat(check.stdout()).contains("RECOVERED");
            replacement.close();
        }
    }

    @Test
    void thirdTaskWaitsAndSucceedsAfterOneSlotReturns() throws Exception {
        try (var runtime = new PythonSandboxRuntime(new ObjectMapper(), "erp-ai-sandbox:local");
             var pool = new AnalysisSandboxPool(runtime, 2)) {
            var first = pool.borrow(Duration.ofSeconds(60));
            var second = pool.borrow(Duration.ofSeconds(60));
            assertThatThrownBy(() -> pool.borrow(Duration.ofMillis(100)))
                    .isInstanceOf(AnalysisSandboxBusyException.class);
            first.close();
            var third = pool.borrow(Duration.ofSeconds(60));
            var run = third.session().executeAnalysis("print('THIRD')", 30, 1024);
            assertThat(run.success()).as(run.stderr()).isTrue();
            assertThat(run.stdout()).contains("THIRD");
            third.close();
            second.close();
        }
    }
}