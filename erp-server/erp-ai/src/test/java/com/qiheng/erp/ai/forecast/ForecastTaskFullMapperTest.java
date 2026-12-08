package com.qiheng.erp.ai.forecast;

import static org.assertj.core.api.Assertions.assertThat;
import java.util.List;
import java.util.Map;
import org.apache.ibatis.session.Configuration;
import org.junit.jupiter.api.Test;

class ForecastTaskFullMapperTest {
    @Test
    void findsOnlySuccessfulFullResultsAndReadsTaskIdsInOneQuery() {
        var config = new Configuration();
        config.addMapper(ForecastTaskMapper.class);
        var latest = config.getMappedStatement(ForecastTaskMapper.class.getName() + ".latestFull")
                .getBoundSql(Map.of("fingerprint", "abc")).getSql().replaceAll("\\s+", " ");
        assertThat(latest).contains("fingerprint = ?", "status = 'COMPLETED'", "full_result_json IS NOT NULL",
                "ORDER BY completed_at DESC, id DESC LIMIT 1");
        var batch = config.getMappedStatement(ForecastTaskMapper.class.getName() + ".fullResults")
                .getBoundSql(Map.of("ids", List.of("101", "102"))).getSql().replaceAll("\\s+", " ");
        assertThat(batch).contains("full_result_json AS fullResultJson", "id IN");
        assertThat(batch.chars().filter(character -> character == '?').count()).isEqualTo(2);
    }

    @Test
    void insertUsesDatabaseClockInsteadOfApplicationTimeForDeadline() {
        var config = new Configuration();
        config.addMapper(ForecastTaskMapper.class);
        var sql = config.getMappedStatement(ForecastTaskMapper.class.getName() + ".insert")
                .getBoundSql(Map.of("taskId", "1", "fingerprint", "abc", "productId", "2", "scope", "ALL",
                        "warehouseId", "3", "method", "HOLT", "periods", 30, "deadlineSeconds", 420L))
                .getSql().replaceAll("\\s+", " ");
        assertThat(sql).contains("DATE_ADD(CURRENT_TIMESTAMP(3), INTERVAL ? SECOND)")
                .doesNotContain("#{deadline}");
    }
}
