package com.qiheng.erp.ai.capability.knowledge.process;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 会话 State 中 processContext 的读取与恢复兼容。
 *
 * <p>Redis JSON 反序列化后 Map key 可能是字符串、value 可能是 Map；这里按字段白名单恢复为
 * Map&lt;Long, ProcessKnowledge&gt;，不依赖默认类型信息。</p>
 */
public final class ProcessContextState {

    private static final Logger log = LoggerFactory.getLogger(ProcessContextState.class);

    private ProcessContextState() {
    }

    public static Map<Long, ProcessKnowledge> read(Object raw, ObjectMapper mapper) {
        Map<Long, ProcessKnowledge> result = new LinkedHashMap<>();
        if (!(raw instanceof Map<?, ?> map) || map.isEmpty()) {
            return result;
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            Long id = parseLong(entry.getKey());
            if (id == null || entry.getValue() == null) {
                continue;
            }
            try {
                ProcessKnowledge knowledge = entry.getValue() instanceof ProcessKnowledge typed
                        ? typed : fromMap(id, entry.getValue());
                if (knowledge != null) {
                    result.put(id, knowledge);
                }
            } catch (RuntimeException error) {
                log.warn("流程知识会话状态项无法恢复 id={} errorType={}", id, error.getClass().getSimpleName());
            }
        }
        return result;
    }

    public static ProcessKnowledge fromEntity(com.qiheng.erp.ai.infrastructure.persistence.entity.AiProcessKnowledge row) {
        return new ProcessKnowledge(row.getId(), row.getKnowledgeType(), row.getProcessCode(),
                row.getOperationCode(), row.getName(), row.getAliases(), row.getDescription(), row.getContent(),
                row.getVersion() == null ? 0 : row.getVersion(), row.getStatus() == null ? 0 : row.getStatus());
    }

    private static ProcessKnowledge fromMap(long keyId, Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }
        long id = longValue(map.get("id"), keyId);
        String knowledgeType = stringValue(map.get("knowledgeType"));
        String processCode = stringValue(map.get("processCode"));
        String operationCode = stringValue(map.get("operationCode"));
        String name = stringValue(map.get("name"));
        List<String> aliases = stringList(map.get("aliases"));
        String description = stringValue(map.get("description"));
        String content = stringValue(map.get("content"));
        int version = intValue(map.get("version"), 0);
        int status = intValue(map.get("status"), 1);
        if (id <= 0 || knowledgeType.isEmpty() || name.isEmpty() || content.isEmpty()) {
            return null;
        }
        return new ProcessKnowledge(id, knowledgeType, processCode, operationCode, name, aliases, description,
                content, version, status);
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
        return List.copyOf(result);
    }

    private static long longValue(Object value, long fallback) {
        Long parsed = parseLong(value);
        return parsed == null ? fallback : parsed;
    }

    private static Long parseLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Long.parseLong(text.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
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

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
