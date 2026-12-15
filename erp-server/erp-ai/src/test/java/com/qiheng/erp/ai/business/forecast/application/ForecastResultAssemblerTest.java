package com.qiheng.erp.ai.business.forecast.application;

import static org.assertj.core.api.Assertions.assertThat;

import java.math.BigDecimal;
import java.time.LocalDate;
import java.util.List;
import org.junit.jupiter.api.Test;

import com.qiheng.erp.ai.business.forecast.domain.ForecastModels;
class ForecastResultAssemblerTest {
    private final LocalDate cutoff = LocalDate.of(2026, 12, 3);

    @Test
    void allTimedOutResultsProduceTimeoutResponse() {
        var response = ForecastResultAssembler.assemble(cutoff, List.of(new ForecastResultAssembler.Item(
                "1", "ALL", null, "HOLT", "TIMEOUT", null, "本次等待超时")));
        assertThat(response.status()).isEqualTo("TIMEOUT");
        assertThat(response.forecastResults().getFirst().reason()).isEqualTo("本次等待超时");
    }

    @Test
    void keepsRequestedOrderAndReturnsFailuresAlongsideSuccess() {
        var point = new ForecastModels.Point(cutoff.plusDays(1), BigDecimal.TEN);
        var chart = new ForecastModels.ChartResponse("COMPLETED", cutoff, List.of(new ForecastModels.ChartObject(
                "1", "商品", "ALL", null, "全部仓库", null, "件", "COMPLETED",
                List.of(), List.of(point), null, null)));
        var response = ForecastResultAssembler.assemble(cutoff, List.of(
                new ForecastResultAssembler.Item("1", "ALL", null, "HOLT", "COMPLETED", chart, null),
                new ForecastResultAssembler.Item("2", "ALL", null, "TSB", "INSUFFICIENT_DATA", null, "历史不足"),
                new ForecastResultAssembler.Item("3", "ALL", null, "CROSTON", "TIMEOUT", null, "本次等待超时")));
        assertThat(response.status()).isEqualTo("PARTIAL");
        assertThat(response.dataCutoff()).isEqualTo(cutoff);
        assertThat(response.forecastResults()).extracting(ForecastResultAssembler.Entry::productId)
                .containsExactly("1", "2", "3");
        assertThat(response.forecastResults()).extracting(ForecastResultAssembler.Entry::method)
                .containsExactly("HOLT", "TSB", "CROSTON");
        assertThat(response.forecastResults().get(0).forecast()).containsExactly(point);
        assertThat(response.forecastResults().get(1).reason()).isEqualTo("历史不足");
        assertThat(response.forecastResults().get(2).status()).isEqualTo("TIMEOUT");
    }

    @Test
    void rejectsCompletedResultWithAnotherCutoffOrObject() {
        var otherDay = new ForecastModels.ChartResponse("COMPLETED", cutoff.minusDays(1),
                List.of(new ForecastModels.ChartObject("1", "商品", "ALL", null, "全部仓库", null, "件",
                        "COMPLETED", List.of(), List.of(), null, null)));
        var otherObject = new ForecastModels.ChartResponse("COMPLETED", cutoff,
                List.of(new ForecastModels.ChartObject("2", "商品", "ALL", null, "全部仓库", null, "件",
                        "COMPLETED", List.of(), List.of(), null, null)));
        var response = ForecastResultAssembler.assemble(cutoff, List.of(
                new ForecastResultAssembler.Item("1", "ALL", null, "HOLT", "COMPLETED", otherDay, null),
                new ForecastResultAssembler.Item("1", "ALL", null, "TSB", "COMPLETED", otherObject, null)));
        assertThat(response.status()).isEqualTo("FAILED");
        assertThat(response.forecastResults()).extracting(ForecastResultAssembler.Entry::status)
                .containsExactly("FAILED", "FAILED");
        assertThat(response.forecastResults().getFirst().reason()).isEqualTo("结果截止日与本次不一致");
        assertThat(response.forecastResults().get(1).reason()).isEqualTo("预测结果与请求对象不一致");
    }
}
