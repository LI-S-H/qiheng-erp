package com.qiheng.erp.ai.business.forecast.domain;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ForecastModelsTest {
    @Test
    void chartReasonIncludesRecentZeroDayWarning() {
        var method = new ForecastModels.MethodResult("MOVING_AVERAGE", "COMPLETED", "forecast-v5",
                Map.of(), List.of(), null, List.of(), null);
        var item = new ForecastModels.ObjectResult("1", "商品", "ALL", null, null, null, "件",
                "COMPLETED", List.of(), List.of(method),
                List.of("最近 4 天（2026-12-05 至 2026-12-08）没有已确认销售出库，预测按零处理，可能低估需求；请确认数据是否已同步"));

        assertThat(ForecastModels.chartReason(item, method)).contains("没有已确认销售出库");
    }

    @Test
    void chartReasonIsNullWhenOnlyGenericZeroFillNoteExists() {
        var method = new ForecastModels.MethodResult("MOVING_AVERAGE", "COMPLETED", "forecast-v5",
                Map.of(), List.of(), null, List.of(), null);
        var item = new ForecastModels.ObjectResult("1", "商品", "ALL", null, null, null, "件",
                "COMPLETED", List.of(), List.of(method),
                List.of("历史无出库的日期按已确认销售出库为零统计，不能代表真实需求为零"));

        assertThat(ForecastModels.chartReason(item, method)).isNull();
    }
}