package com.qiheng.erp.ai.agent.knowledge.context;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.OptionalInt;
import java.util.TreeMap;

/**
 * 三层共享的省略记录：只保存“最后一次已提示的知识版本”，不保存正文、名称或时间。
 *
 * <p>记录在真正把补读提示展示给模型后才写入；同版本再次命中静默跳过，新版本再次命中时
 * 懒更新版本并重新提示；后续成功纳入权威 Map 时删除对应记录。</p>
 */
public final class KnowledgeOmissionState {

    public static final String STATE_KEY = "omittedKnowledgeRefs";
    public static final String METADATA_KEY = "omittedKnowledgeRefsState";
    public static final String METRIC = "METRIC";
    public static final String DOMAIN = "DOMAIN";
    public static final String PROCESS = "PROCESS";

    private final Map<String, Map<Long, Integer>> refs;

    private KnowledgeOmissionState(Map<String, Map<Long, Integer>> refs) {
        this.refs = refs;
    }

    public static KnowledgeOmissionState empty() {
        return new KnowledgeOmissionState(Map.of());
    }

    /** 从 State 原始值恢复，兼容 Redis 反序列化后的字符串 key/value。 */
    public static KnowledgeOmissionState read(Object raw) {
        if (!(raw instanceof Map<?, ?> outer) || outer.isEmpty()) {
            return empty();
        }
        Map<String, Map<Long, Integer>> copy = new LinkedHashMap<>();
        for (Map.Entry<?, ?> layerEntry : outer.entrySet()) {
            String layer = normalizeLayer(layerEntry.getKey());
            if (layer == null || !(layerEntry.getValue() instanceof Map<?, ?> inner) || inner.isEmpty()) {
                continue;
            }
            Map<Long, Integer> entries = new TreeMap<>();
            for (Map.Entry<?, ?> entry : inner.entrySet()) {
                Long id = parseLong(entry.getKey());
                Integer version = parseInt(entry.getValue());
                if (id != null && id > 0 && version != null && version > 0) {
                    entries.put(id, version);
                }
            }
            if (!entries.isEmpty()) {
                copy.put(layer, Collections.unmodifiableMap(new LinkedHashMap<>(entries)));
            }
        }
        return new KnowledgeOmissionState(Collections.unmodifiableMap(copy));
    }

    /** 当前记录的已提示版本；无记录返回空。 */
    public OptionalInt version(String layer, long id) {
        Integer value = layerMap(layer).get(id);
        return value == null ? OptionalInt.empty() : OptionalInt.of(value);
    }

    /** 同版本已提示过则静默，不需要再次展示补读提示。 */
    public boolean alreadyPrompted(String layer, long id, int version) {
        return version(layer, id).orElse(-1) == version;
    }

    /** 记录本轮已经展示补读提示的版本。 */
    public KnowledgeOmissionState withPrompted(String layer, long id, int version) {
        if (layer == null || id <= 0 || version <= 0) {
            return this;
        }
        Map<String, Map<Long, Integer>> copy = mutableCopy();
        copy.computeIfAbsent(layer, ignored -> new TreeMap<>()).put(id, version);
        return new KnowledgeOmissionState(immutable(copy));
    }

    /** 知识已正式纳入权威 Map 或已确认失效时清理对应记录。 */
    public KnowledgeOmissionState without(String layer, long id) {
        if (layer == null || id <= 0) {
            return this;
        }
        Map<String, Map<Long, Integer>> copy = mutableCopy();
        Map<Long, Integer> entries = copy.get(layer);
        if (entries != null) {
            entries.remove(id);
            if (entries.isEmpty()) {
                copy.remove(layer);
            }
        }
        return new KnowledgeOmissionState(immutable(copy));
    }

    /** 写入 State 的结构；外层 String、内层 Long 键可被框架序列化。 */
    public Map<String, Map<Long, Integer>> asStateMap() {
        return refs;
    }

    public boolean isEmpty() {
        return refs.isEmpty();
    }

    public Map<Long, Integer> layerEntries(String layer) {
        return layerMap(layer);
    }

    private Map<Long, Integer> layerMap(String layer) {
        String key = normalizeLayer(layer);
        return key == null ? Map.of() : refs.getOrDefault(key, Map.of());
    }

    private Map<String, Map<Long, Integer>> mutableCopy() {
        Map<String, Map<Long, Integer>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Map<Long, Integer>> entry : refs.entrySet()) {
            copy.put(entry.getKey(), new TreeMap<>(entry.getValue()));
        }
        return copy;
    }

    private static Map<String, Map<Long, Integer>> immutable(Map<String, Map<Long, Integer>> source) {
        if (source.isEmpty()) {
            return Map.of();
        }
        Map<String, Map<Long, Integer>> copy = new LinkedHashMap<>();
        for (Map.Entry<String, Map<Long, Integer>> entry : source.entrySet()) {
            if (!entry.getValue().isEmpty()) {
                copy.put(entry.getKey(), Collections.unmodifiableMap(new LinkedHashMap<>(entry.getValue())));
            }
        }
        return Collections.unmodifiableMap(copy);
    }

    private static String normalizeLayer(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value).trim().toUpperCase();
        return switch (text) {
            case METRIC, DOMAIN, PROCESS -> text;
            default -> null;
        };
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

    private static Integer parseInt(Object value) {
        if (value instanceof Number number) {
            return number.intValue();
        }
        if (value instanceof String text && !text.isBlank()) {
            try {
                return Integer.parseInt(text.trim());
            } catch (NumberFormatException ignored) {
                return null;
            }
        }
        return null;
    }
}
