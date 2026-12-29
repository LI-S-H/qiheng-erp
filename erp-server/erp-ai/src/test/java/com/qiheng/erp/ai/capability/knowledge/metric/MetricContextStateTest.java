package com.qiheng.erp.ai.capability.knowledge.metric;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDependency;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;

class MetricContextStateTest {

    @Test
    void restoresStringKeyedMapValuesAfterCheckpointDegrade() {
        ObjectMapper mapper = new ObjectMapper();
        MetricDefinition definition = new MetricDefinition(1005L, "库存金额", "定义", "公式",
                List.of(new MetricDependency("依赖", List.of("warehouse_stock"), "说明")),
                List.of("要求"), "元", "warehouse", 1, 3);
        // 模拟 Checkpoint 反序列化后 key 变字符串、value 变普通 Map
        Object raw = Map.of("1005", mapper.convertValue(definition, Map.class), "坏数据", Map.of());
        Map<Long, MetricDefinition> restored = MetricContextState.read(raw, mapper);
        assertThat(restored).containsOnlyKeys(1005L);
        MetricDefinition value = restored.get(1005L);
        assertThat(value.name()).isEqualTo("库存金额");
        assertThat(value.version()).isEqualTo(3);
        assertThat(value.dependencies()).singleElement().satisfies(dep -> {
            assertThat(dep.tables()).containsExactly("warehouse_stock");
            assertThat(dep.acquisition()).isEqualTo("说明");
        });
    }

    @Test
    void readsNullNonMapAndPartialEntriesSafely() {
        ObjectMapper mapper = new ObjectMapper();
        assertThat(MetricContextState.read(null, mapper)).isEmpty();
        assertThat(MetricContextState.read("坏数据", mapper)).isEmpty();
        assertThat(MetricContextState.read(Map.of(), mapper)).isEmpty();
        Map<Object, Object> raw = new java.util.HashMap<>();
        raw.put("100", Map.of("id", "100", "name", "库存金额", "version", "3", "status", "1",
                "dependencies", "不是数组", "requirements", List.of("要求", 1)));
        raw.put("bad", Map.of("name", "坏 key"));
        raw.put(null, Map.of("name", "空 key"));
        raw.put("200", null);
        Map<Long, MetricDefinition> restored = MetricContextState.read(raw, mapper);
        assertThat(restored).containsOnlyKeys(100L);
        MetricDefinition value = restored.get(100L);
        assertThat(value.name()).isEqualTo("库存金额");
        assertThat(value.version()).isEqualTo(3);
        assertThat(value.status()).isEqualTo(1);
        assertThat(value.dependencies()).isEmpty();
        assertThat(value.requirements()).containsExactly("要求", "1");
    }

    @Test
    void readsTypedMapAndSortsStableById() {
        MetricDefinition second = new MetricDefinition(2L, "二", "", "", List.of(), List.of(), "", "warehouse", 1, 1);
        MetricDefinition first = new MetricDefinition(1L, "一", "", "", List.of(), List.of(), "", "warehouse", 1, 1);
        Map<Long, MetricDefinition> restored = MetricContextState.read(Map.of(2L, second, 1L, first), null);
        assertThat(restored.keySet()).containsExactly(1L, 2L);
    }
}
