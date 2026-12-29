package com.qiheng.erp.ai.capability.knowledge.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.qiheng.erp.search.SearchIndexService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.scheduling.annotation.Scheduled;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/** 只回收当前领域服务明确创建且已脱离全部别名的物理索引。 */
public final class DomainIndexCleanupJob {
    private static final Logger log = LoggerFactory.getLogger(DomainIndexCleanupJob.class);
    private final DomainIndexService service;
    private final SearchIndexService indices;
    private final long protectionMs;

    public DomainIndexCleanupJob(DomainIndexService service, SearchIndexService indices, long protectionMs) {
        if (protectionMs <= 0) {
            throw new IllegalArgumentException("领域索引清理保护时间必须为正");
        }
        this.service = service;
        this.indices = indices;
        this.protectionMs = protectionMs;
    }

    /** 延迟首轮执行。每轮重新读取 ES，不重放上一轮的删除请求。 */
    @Scheduled(initialDelayString = "${erp.ai.domain-knowledge.cleanup.interval-ms:3600000}",
            fixedDelayString = "${erp.ai.domain-knowledge.cleanup.interval-ms:3600000}")
    public void clean() {
        try {
            service.runCleanupIfIdle(this::scan);
        } catch (RuntimeException failure) {
            log.warn("领域索引清理核对失败，等待下轮 error={}", failure.getClass().getSimpleName());
        }
    }

    private void scan() {
        String alias = service.alias();
        long cutoff = System.currentTimeMillis() - protectionMs;
        var first = candidates(alias, cutoff);
        if (first.isEmpty()) {
            return;
        }
        // 两次批量读取，删除前要求同名、同 UUID、仍未绑定任何别名。
        var confirmed = candidates(alias, cutoff);
        first.forEach((name, uuid) -> {
            if (uuid.equals(confirmed.get(name))) {
                try {
                    indices.deleteIndex(name);
                    log.info("已清理过期领域物理索引 index={}", name);
                } catch (RuntimeException failure) {
                    log.warn("清理领域索引失败，下轮重新核对 index={} error={}", name,
                            failure.getClass().getSimpleName());
                }
            }
        });
    }

    private Map<String, String> candidates(String alias, long cutoff) {
        String prefix = alias + "_v";
        Pattern managed = Pattern.compile(Pattern.quote(prefix) + "[0-9]+");
        var current = indices.aliasIndices(alias);
        var previous = indices.aliasIndices(alias + "_previous");
        if (current.size() != 1 || previous.size() > 1 || previous.contains(current.getFirst())) {
            return Map.of();
        }
        JsonNode all = indices.indexMetadata(prefix);
        if (!all.path(current.getFirst()).path("aliases").has(alias)
                || !previous.isEmpty() && !all.path(previous.getFirst()).path("aliases").has(alias + "_previous")) {
            return Map.of();
        }
        Map<String, String> result = new LinkedHashMap<>();
        all.fields().forEachRemaining(entry -> {
            String name = entry.getKey();
            JsonNode index = entry.getValue();
            JsonNode aliases = index.path("aliases");
            JsonNode settings = index.path("settings").path("index");
            long created = settings.path("creation_date").asLong(-1);
            String uuid = settings.path("uuid").asText("");
            if (managed.matcher(name).matches() && aliases.isObject() && aliases.isEmpty()
                    && created > 0 && created <= cutoff && !uuid.isBlank()
                    && "erp-domain-rag".equals(index.at("/mappings/_meta/managed_by").asText())) {
                result.put(name, uuid);
            }
        });
        return result;
    }
}
