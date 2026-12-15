package com.qiheng.erp.ai.capability.python;

import static org.assertj.core.api.Assertions.assertThat;

import com.fasterxml.jackson.databind.ObjectMapper;
import java.time.Duration;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** 手动启用：记录分析池创建、复用、清理和异常重建耗时。 */
@EnabledIfEnvironmentVariable(named = "ERP_ANALYSIS_TIMING_IT", matches = "true")
class AnalysisSandboxPoolTimingIT {
    @Test
    void recordsBorrowCleanupAndRebuildTimings() throws Exception {
        try (var runtime = new PythonSandboxRuntime(new ObjectMapper(), "erp-ai-sandbox:local");
             var pool = new AnalysisSandboxPool(runtime, 1)) {
            long started = System.nanoTime();
            var first = pool.borrow(Duration.ofSeconds(60));
            long created = elapsedMillis(started);
            started = System.nanoTime();
            var run = first.session().executeAnalysis("print('TIMING')", 30, 1024);
            long executed = elapsedMillis(started);
            assertThat(run.success()).as(run.stderr()).isTrue();
            started = System.nanoTime();
            first.close();
            long cleaned = elapsedMillis(started);

            started = System.nanoTime();
            var reused = pool.borrow(Duration.ofSeconds(60));
            long reusedBorrow = elapsedMillis(started);
            assertThat(reused.recreated()).isFalse();
            reused.close();

            var failing = pool.borrow(Duration.ofSeconds(60));
            var timeout = failing.session().executeAnalysis("""
                    import time
                    time.sleep(30)
                    """, 1, 1024);
            assertThat(timeout.errorType()).isEqualTo("TIMEOUT");
            started = System.nanoTime();
            failing.cancel();
            failing.close();
            var replacement = pool.borrow(Duration.ofSeconds(60));
            long rebuilt = elapsedMillis(started);
            assertThat(replacement.recreated()).isTrue();
            replacement.close();

            System.out.println("ANALYSIS_POOL_TIMING createMs=" + created + " executeMs=" + executed
                    + " cleanupMs=" + cleaned + " reuseBorrowMs=" + reusedBorrow + " rebuildAndBorrowMs=" + rebuilt);
        }
    }

    private long elapsedMillis(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }
}