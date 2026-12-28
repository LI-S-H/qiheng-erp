package com.qiheng.erp.ai.capability.knowledge.domain;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 会话 State 中 domainKnowledge 的读取与恢复兼容。
 *
 * <p>Redis JSON 反序列化后 Map key 可能是字符串、value 可能是 Map；这里按字段白名单恢复为
 * 单层 Map&lt;Long, DomainKnowledgeBlock&gt;，键还原 long，不依赖默认类型信息。</p>
 */
public final class DomainContextState {

    private static final Logger log = LoggerFactory.getLogger(DomainContextState.class);

    private DomainContextState() {
    }

    /**
     * 从 State 原始值读取知识 Map；损坏项忽略并记录告警。
     *
     * @param raw    State 中 domainKnowledge 原始值
     * @param mapper JSON 序列化器
     * @return 保持原有顺序的单层 Map
     */
    public static Map<Long, DomainKnowledgeBlock> read(Object raw, ObjectMapper mapper) {
        Map<Long, DomainKnowledgeBlock> result = new LinkedHashMap<>();
        if (!(raw instanceof Map<?, ?> map) || map.isEmpty()) {
            return result;
        }
        for (Map.Entry<?, ?> entry : map.entrySet()) {
            Long id = parseLong(entry.getKey());
            if (id == null || entry.getValue() == null) {
                continue;
            }
            try {
                DomainKnowledgeBlock block = entry.getValue() instanceof DomainKnowledgeBlock typed
                        ? typed : fromMap(id, entry.getValue());
                if (block != null) {
                    result.put(id, block);
                }
            } catch (RuntimeException error) {
                log.warn("领域知识会话状态项无法恢复 id={} errorType={}", id, error.getClass().getSimpleName());
            }
        }
        return result;
    }

    private static DomainKnowledgeBlock fromMap(long keyId, Object value) {
        if (!(value instanceof Map<?, ?> map)) {
            return null;
        }
        long id = longValue(map.get("id"), keyId);
        long documentId = longValue(map.get("documentId"), 0);
        int documentVersion = intValue(map.get("documentVersion"), 0);
        Long parentId = nullableLong(map.get("parentId"));
        String title = stringValue(map.get("title"));
        String sectionPath = stringValue(map.get("sectionPath"));
        String content = stringValue(map.get("content"));
        String contentHash = stringValue(map.get("contentHash"));
        int tokenCount = intValue(map.get("tokenCount"), 0);
        int sortOrder = intValue(map.get("sortOrder"), 0);
        boolean searchable = boolValue(map.get("searchable"), parentId == null);
        if (documentId <= 0 || content.isEmpty()) {
            return null;
        }
        return new DomainKnowledgeBlock(id, documentId, documentVersion, parentId, title, sectionPath,
                content, contentHash, tokenCount, sortOrder, searchable);
    }

    private static long longValue(Object value, long fallback) {
        Long parsed = nullableLong(value);
        return parsed == null ? fallback : parsed;
    }

    private static Long nullableLong(Object value) {
        if (value instanceof Number number) {
            return number.longValue();
        }
        return parseLong(value);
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

    private static boolean boolValue(Object value, boolean fallback) {
        if (value instanceof Boolean bool) {
            return bool;
        }
        if (value instanceof String text && !text.isBlank()) {
            return Boolean.parseBoolean(text.trim());
        }
        return fallback;
    }

    private static String stringValue(Object value) {
        return value == null ? "" : String.valueOf(value);
    }
}
