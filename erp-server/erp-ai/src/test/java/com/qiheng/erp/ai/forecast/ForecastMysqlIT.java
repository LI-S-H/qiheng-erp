package com.qiheng.erp.ai.forecast;

import static org.assertj.core.api.Assertions.assertThat;

import com.qiheng.erp.ai.mapper.ForecastMapper;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.qiheng.erp.ai.forecast.algorithm.ForecastAlgorithmRunner;
import com.qiheng.erp.ai.python.sandbox.PythonSandboxRuntime;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneId;
import java.time.LocalDateTime;
import java.util.List;
import org.apache.ibatis.datasource.unpooled.UnpooledDataSource;
import org.apache.ibatis.mapping.Environment;
import org.apache.ibatis.session.Configuration;
import org.apache.ibatis.session.SqlSessionFactoryBuilder;
import org.apache.ibatis.transaction.jdbc.JdbcTransactionFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

/** 在专用隔离数据库中验证真实 SQL 和用户缓存隔离。 */
@EnabledIfEnvironmentVariable(named = "ERP_FORECAST_MYSQL_IT", matches = "true")
class ForecastMysqlIT {
    @Test
    void readsConfirmedSalesAcrossWarehousesAndIsolatesCacheByUser() throws Exception {
        String url = System.getenv("ERP_FORECAST_MYSQL_URL");
        String password = System.getenv("ERP_FORECAST_MYSQL_PASSWORD");
        assertThat(url).contains("/forecast_test?");
        assertThat(password).as("ERP_FORECAST_MYSQL_PASSWORD").isNotBlank();
        var dataSource = new UnpooledDataSource("com.mysql.cj.jdbc.Driver", url, "root", password);
        var config = new Configuration(new Environment("forecast-test", new JdbcTransactionFactory(), dataSource));
        config.addMapper(ForecastMapper.class);
        try (var session = new SqlSessionFactoryBuilder().build(config).openSession()) {
            long id = System.currentTimeMillis();
            try (var statement = session.getConnection().createStatement()) {
                statement.executeUpdate("INSERT INTO product (id, product_code, product_name) VALUES (" + id + ",'p" + id + "','测试商品')");
                statement.executeUpdate("INSERT INTO warehouse (id, warehouse_code, warehouse_name, status) VALUES (" + id + ",'w" + id + "','启用" + id + "',1),(" + (id + 1) + ",'x" + id + "','停用" + id + "',0)");
                for (int i = 0; i < 4; i++) {
                    long bill = id * 10 + i;
                    String type = i == 3 ? "ADJUST_OUT" : "SALES_OUT";
                    String status = i == 2 ? "PENDING_CONFIRM" : "CONFIRMED";
                    String entry = i == 1 ? "MANUAL_SUPPLEMENT" : "SOURCE_GENERATED";
                    long warehouse = i == 1 ? id + 1 : id;
                    statement.executeUpdate("INSERT INTO outbound_bill (id,outbound_no,outbound_type,warehouse_id,warehouse_name,status,confirmed_at,entry_mode) VALUES (" + bill + ",'b" + bill + "','" + type + "'," + warehouse + ",'测试','" + status + "','2026-11-10 12:00:00','" + entry + "')");
                    statement.executeUpdate("INSERT INTO outbound_bill_item (id,outbound_bill_id,outbound_no,product_id,product_code,product_name,current_qty) VALUES (" + bill + "," + bill + ",'b" + bill + "'," + id + ",'p','测试'," + (i + 1) * 100 + ")");
                }
            }
            var mapper = session.getMapper(ForecastMapper.class);
            var start = LocalDateTime.of(2026, 11, 1, 0, 0);
            var end = LocalDateTime.of(2026, 12, 1, 0, 0);
            assertThat(mapper.history(List.of(id), start, end, List.of()))
                    .extracting(ForecastMapper.HistoryRow::quantity).containsExactly(100L, 200L);
            assertThat(mapper.history(List.of(id), start, end, List.of(id + 1)))
                    .extracting(ForecastMapper.HistoryRow::quantity).containsExactly(200L);
            String key = "a".repeat(64);
            mapper.save(id, List.of(new ForecastMapper.CacheWrite(key, "{\"value\":1}")));
            assertThat(mapper.cached(id, List.of(key))).hasSize(1);
            assertThat(mapper.cached(id + 1, List.of(key))).isEmpty();
            session.commit();
            if ("true".equals(System.getenv("ERP_FORECAST_SANDBOX_IT"))) {
                var json = new ObjectMapper().registerModule(new JavaTimeModule());
                try (var runtime = new PythonSandboxRuntime(json, "erp-ai-sandbox:local")) {
                    var clock = Clock.fixed(Instant.parse("2026-11-17T02:00:00Z"), ZoneId.of("Asia/Shanghai"));
                    var service = new ForecastService(mapper, new ForecastAlgorithmRunner(json), runtime, json, clock);
                    var request = new ForecastModels.Request(List.of(new ForecastModels.ObjectRequest(String.valueOf(id), "ALL", null)), "MOVING_AVERAGE", 2);
                    var first = service.forecast(id, request);
                    assertThat(first.status()).isEqualTo("COMPLETED");
                    assertThat(first.objects().getFirst().methods().getFirst().forecast())
                            .extracting(ForecastModels.Point::quantity).allMatch(quantity -> quantity.doubleValue() == 0.43);
                    var second = service.forecast(id, request);
                    assertThat(second.objects().getFirst().methods().getFirst().calculatedAt())
                            .isEqualTo(first.objects().getFirst().methods().getFirst().calculatedAt());
                    session.commit();
                }
            }
        }
    }
}
