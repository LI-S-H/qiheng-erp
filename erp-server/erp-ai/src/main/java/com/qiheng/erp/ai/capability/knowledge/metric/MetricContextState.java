package com.qiheng.erp.ai.capability.knowledge.metric;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDependency;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * 会话 State 中 metricContext 的读取与恢复兼容；写入由 {@link MetricStateHook} 负责。
 *
 * <p>Checkpoint 反序列化后 Map 的 key 可能是字符串、value 可能是 Map；这里按字段白名单
 * 兼容读取并转为 Map&lt;Long, MetricDefinition&gt;，不依赖默认类型信息。</p>
 */
public final class MetricContextState {

    private static final Logger log = LoggerFactory.getLogger(MetricContextState.class);

    private MetricContextState() {
    }

    /** 从 State 中的原始值读取指标 Map；空值和损坏项忽略并记录告警。 */
    public static Map<Long, MetricDefinition> read(Object raw, ObjectMapper mapper) {
        if (!(raw instanceof Map<?, ?> map) || map.isEmpty()) {
            return new LinkedHashMap<>();
        }
        Map<Long, MetricDefinition> result = new TreeMap<>();
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            Long id = parseId(entry.getKey());
            Object value = entry.getValue();
            if (id == null || value == null) {
                continue;
            }
            try {
                MetricDefinition definition = value instanceof MetricDefinition typed
                        ? typed : fromMap(id, value);
                if (definition != null) {
                    result.put(id, definition);
                }
            } catch (RuntimeException error) {
                log.warn("指标会话状态项无法恢复 id={} errorType={} message={}", id,
                        error.getClass().getSimpleName(), error.getMessage());
            }
        }
        return new LinkedHashMap<>(result);
    }

    private static MetricDefinition fromMap(Long id, Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }
        long recordId = longValue(map.get("id"), id);
        return new MetricDefinition(recordId,
                stringValue(map.get("name")),
                stringValue(map.get("description")),
                stringValue(map.get("formula")),
                dependencies(map.get("dependencies")),
                stringList(map.get("requirements")),
                stringValue(map.get("unit")),
                stringValue(map.get("moduleCode")),
                intValue(map.get("status"), 0),
                intValue(map.get("version"), 0));
    }

    private static List<MetricDependency> dependencies(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<MetricDependency> result = new ArrayList<>();
        for (Object item : list) {
            if (item instanceof MetricDependency dependency) {
                result.add(dependency);
            } else if (item instanceof Map<?, ?> map) {
                result.add(new MetricDependency(stringValue(map.get("name")),
                        stringList(map.get("tables")), stringValue(map.get("acquisition"))));
            }
        }
        return result;
    }

    private static List<String> stringList(Object value) {
        if (!(value instanceof List<?> list)) {
            return List.of();
        }
        List<String> result = new ArrayList<>();
        for (Object item : list) {
            if (item != null) {
                result.add(String.valueOf(item));
            }
        }
        return result;
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }

    private static int intValue(Object value, int fallback) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static long longValue(Object value, long fallback) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ignored) {
                return fallback;
            }
        }
        return fallback;
    }

    private static Long parseId(Object key) {
        if (key instanceof Number number) {
            return number.longValue();
        }
        if (key instanceof String text && !text.isBlank()) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException error) {
                return null;
            }
        }
        return null;
    }
}
