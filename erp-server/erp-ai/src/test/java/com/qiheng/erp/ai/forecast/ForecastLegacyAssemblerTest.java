package com.qiheng.erp.ai.forecast;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

class ForecastLegacyAssemblerTest {
    @Test
    void combinesFullResultsWithoutDiscardingHistoryOrLimitations() {
        var cutoff = LocalDate.of(2026, 12, 6);
        var history = List.of(new ForecastModels.Point(cutoff.minusDays(60), java.math.BigDecimal.ONE));
        var first = new ForecastModels.ObjectResult("1", "商品", "ALL", null, "全部仓库", null, "件",
                "COMPLETED", history, List.of(), List.of("限制"));
        var second = new ForecastModels.ObjectResult("2", "商品二", "ALL", null, "全部仓库", null, "件",
                "INSUFFICIENT_DATA", List.of(), List.of(), List.of("历史不足"));
        var result = ForecastLegacyAssembler.assemble(List.of(
                new ForecastModels.Response("COMPLETED", cutoff, null, List.of(first)),
                new ForecastModels.Response("INSUFFICIENT_DATA", cutoff, null, List.of(second))));
        assertThat(result.status()).isEqualTo("PARTIAL");
        assertThat(result.objects()).containsExactly(first, second);
        assertThat(result.objects().getFirst().history()).containsExactlyElementsOf(history);
        assertThat(result.objects().getFirst().limitations()).containsExactly("限制");
    }

    @Test
    void marksMismatchedCutoffAsFailedAndRejectsMissingFullResults() {
        var first = new ForecastModels.ObjectResult("1", "商品", "ALL", null, "全部仓库", null, "件",
                "COMPLETED", List.of(), List.of(), List.of());
        var second = new ForecastModels.ObjectResult("2", "商品二", "ALL", null, "全部仓库", null, "件",
                "COMPLETED", List.of(), List.of(), List.of());
        var result = ForecastLegacyAssembler.assemble(List.of(
                new ForecastModels.Response("COMPLETED", LocalDate.of(2026, 12, 6), null, List.of(first)),
                new ForecastModels.Response("COMPLETED", LocalDate.of(2026, 12, 7), null, List.of(second))));
        assertThat(result.status()).isEqualTo("PARTIAL");
        assertThat(result.objects()).extracting(ForecastModels.ObjectResult::status)
                .containsExactly("COMPLETED", "FAILED");
        assertThat(result.objects().get(1).limitations()).contains("结果截止日与本次不一致");
        assertThatThrownBy(() -> ForecastLegacyAssembler.assemble(List.of(
                new ForecastModels.Response("COMPLETED", LocalDate.of(2026, 12, 6), null, List.of()))))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
