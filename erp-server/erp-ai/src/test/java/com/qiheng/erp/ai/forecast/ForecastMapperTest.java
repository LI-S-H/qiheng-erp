package com.qiheng.erp.ai.forecast;

import static org.assertj.core.api.Assertions.assertThat;

import com.qiheng.erp.ai.mapper.ForecastMapper;
import java.time.LocalDateTime;
import java.util.HashMap;
import java.util.List;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

class ForecastMapperTest {
    @Test
    void historySqlUsesConfirmedSalesAndLimitsSpecificWarehouses() {
        var config = new Configuration();
        config.addMapper(ForecastMapper.class);
        var statement = config.getMappedStatement(ForecastMapper.class.getName() + ".history");
        var params = new HashMap<String, Object>();
        params.put("products", List.of(1L, 2L));
        params.put("warehouses", List.of(3L));
        params.put("start", LocalDateTime.of(2026, 1, 1, 0, 0));
        params.put("end", LocalDateTime.of(2026, 2, 1, 0, 0));
        String sql = statement.getBoundSql(params).getSql().replaceAll("\\s+", " ");
        assertThat(sql).contains("b.status = 'CONFIRMED'", "b.outbound_type = 'SALES_OUT'",
                "b.deleted = 0", "w.deleted = 0", "b.confirmed_at >= ?", "b.confirmed_at < ?",
                "b.warehouse_id IN", "SUM(i.current_qty)");
        assertThat(sql).doesNotContain("SOURCE_GENERATED", "w.status = 1");
        params.put("warehouses", List.of());
        assertThat(statement.getBoundSql(params).getSql()).doesNotContain("b.warehouse_id IN");
    }
}
