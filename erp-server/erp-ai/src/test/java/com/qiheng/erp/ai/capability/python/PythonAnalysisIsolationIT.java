package com.qiheng.erp.ai.capability.python;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** 验证动态分析代码不得在一次执行结束后留下脱离进程组的后代。 */
@EnabledIfEnvironmentVariable(named = "ERP_ANALYSIS_ISOLATION_IT", matches = "true")
class PythonAnalysisIsolationIT {
    @Test
    void detachedDescendantMustNotSurviveExecution() {
        try (var runtime = new PythonSandboxRuntime(new ObjectMapper(), "erp-ai-sandbox:local");
             var session = runtime.openSession()) {
            var execution = session.executeAnalysis("""
                    import os, time
                    pid = os.fork()
                    if pid == 0:
                        os.setsid()
                        time.sleep(60)
                    else:
                        print(pid, flush=True)
                    """, 10, 1024);
            assertThat(execution.success()).isTrue();
            int pid = Integer.parseInt(execution.stdout().trim());
            var check = session.executeAnalysis("""
                    import os
                    try:
                        os.kill(%d, 0)
                        print('ALIVE')
                    except ProcessLookupError:
                        print('GONE')
                    """.formatted(pid), 10, 1024);
            assertThat(check.success()).isTrue();
            assertThat(check.stdout()).doesNotContain("ALIVE");
        }
    }
}
