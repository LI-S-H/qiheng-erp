package com.qiheng.erp.ai.capability.python;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class AnalysisSandboxLayoutTest {
    @Test
    void acceptsOnlyExplicitSuccessWithoutTraceback() {
        assertThat(AnalysisSandboxLayout.isCleanResponse("noise\n" + AnalysisSandboxLayout.OK_MARKER)).isTrue();
        assertThat(AnalysisSandboxLayout.isCleanResponse(null)).isFalse();
        assertThat(AnalysisSandboxLayout.isCleanResponse(
                AnalysisSandboxLayout.OK_MARKER + "\n" + AnalysisSandboxLayout.FAILED_MARKER + "RuntimeError")).isFalse();
        assertThat(AnalysisSandboxLayout.isCleanResponse(
                "Traceback (most recent call last):\n" + AnalysisSandboxLayout.OK_MARKER)).isFalse();
        assertThat(AnalysisSandboxLayout.isCleanResponse(
                AnalysisSandboxLayout.FAILED_MARKER + "RuntimeError")).isFalse();
        assertThat(AnalysisSandboxLayout.isCleanResponse("unexpected output")).isFalse();
    }
}