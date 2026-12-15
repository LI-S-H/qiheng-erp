package com.qiheng.erp.ai.capability.python;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** 手动启用：验证正式受控执行路径在外层超时后不会归还旧容器。 */
@EnabledIfEnvironmentVariable(named = "ERP_ANALYSIS_SUPERVISOR_IT", matches = "true")
class PythonAnalysisSupervisorIT {
    @Test
    void outerTimeoutDestroysContainerAndReplacementIsHealthy() throws Exception {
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
}