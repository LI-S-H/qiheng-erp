package com.qiheng.erp.ai.infrastructure.persistence.mapper;

import static org.assertj.core.api.Assertions.assertThat;

import com.qiheng.erp.ai.infrastructure.persistence.mapper.ForecastMapper;
import java.time.LocalDateTime;
import java.util.HashMap;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

class ForecastMapperTest {
    @Test
    void historySqlUsesConfirmedSalesAndLimitsSpecificWarehouses() {
        var config = new Configuration();
        config.addMapper(ForecastMapper.class);
        var statement = config.getMappedStatement(ForecastMapper.class.getName() + ".history");
        var params = new HashMap<String, Object>();
        params.put("product", 1L);
        params.put("warehouse", 3L);
        params.put("start", LocalDateTime.of(2026, 1, 1, 0, 0));
        params.put("end", LocalDateTime.of(2026, 2, 1, 0, 0));
        String sql = statement.getBoundSql(params).getSql().replaceAll("\\s+", " ");
        assertThat(sql).contains("b.status = 'CONFIRMED'", "b.outbound_type = 'SALES_OUT'",
                "b.deleted = 0", "w.deleted = 0", "b.confirmed_at >= ?", "b.confirmed_at < ?",
                "i.product_id = ?", "b.warehouse_id = ?", "SUM(i.current_qty)");
        assertThat(sql).doesNotContain("SOURCE_GENERATED", "w.status = 1", "b.warehouse_id IN");
        params.put("warehouse", null);
        assertThat(statement.getBoundSql(params).getSql()).doesNotContain("b.warehouse_id = ?", "b.warehouse_id IN");
    }
}