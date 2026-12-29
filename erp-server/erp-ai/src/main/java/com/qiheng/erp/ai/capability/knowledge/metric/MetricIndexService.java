package com.qiheng.erp.ai.capability.knowledge.metric;

import com.qiheng.erp.ai.infrastructure.config.properties.AiMetricProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiMetric;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiMetricMapper;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchIndexService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.Collection;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 指标 ES 索引管理：初始化、全量重建、按 ID 同步、停用和删除同步、失败追踪与重试。
 *
 * <p>MySQL 是权威来源；全量重建先写入临时物理索引，核对数量与失败项后才原子切换别名，
 * 失败时保留旧索引。写入使用 external_gte 版本保护，旧版本不能覆盖新版本。</p>
 */
public final class MetricIndexService {

    private static final Logger log = LoggerFactory.getLogger(MetricIndexService.class);
    private static final AtomicLong PHYSICAL_SEQUENCE = new AtomicLong();
    private final AiMetricMapper mapper;
    private final SearchIndexService indices;
    private final SearchDocumentService documents;
    private final AiMetricProperties properties;
    private final Map<Long, MetricSyncReport.Failure> failures = new ConcurrentHashMap<>();
    /** 重建/初始化等整批失败无法归到单个指标 ID，单独保留最近一次报告供诊断与重试。 */
    private volatile MetricSyncReport lastActionFailure;

    public MetricIndexService(AiMetricMapper mapper, SearchIndexService indices,
                              SearchDocumentService documents, AiMetricProperties properties) {
        this.mapper = mapper;
        this.indices = indices;
        this.documents = documents;
        this.properties = properties;
    }

    public String alias() {
        return properties.indexName();
    }

    /** 确保索引别名存在；已存在时不改动数据。首次初始化创建空索引，数据由重建加载。 */
    public synchronized MetricSyncReport initialize() {
        long started = System.nanoTime();
        String alias = alias();
        try {
            if (indices.aliasExists(alias)) {
                List<String> current = indices.aliasIndices(alias);
                clearActionFailure("initialize");
                return new MetricSyncReport("initialize", alias, current.stream().findFirst().orElse(null),
                        0, 0, 0, List.of(), null, elapsed(started), current);
            }
            if (indices.indexExists(alias)) {
                String error = "存在同名实体索引而非别名，无法自动初始化：请确认并迁移后重试";
                return trackFailure(new MetricSyncReport("initialize", alias, alias, 0, 0, 0, List.of(), error,
                        elapsed(started), List.of()));
            }
            String physical = newPhysicalName();
            indices.createIndex(physical, MetricIndexSchema.DEFINITION);
            indices.switchAlias(alias, physical, List.of());
            indices.refresh(alias);
            clearActionFailure("initialize");
            return new MetricSyncReport("initialize", alias, physical, 0, 0, 0, List.of(), null,
                    elapsed(started), List.of());
        } catch (RuntimeException error) {
            log.warn("指标索引初始化失败 alias={} errorType={}", alias, error.getClass().getSimpleName());
            return trackFailure(new MetricSyncReport("initialize", alias, null, 0, 0, 0, List.of(),
                    error.getClass().getSimpleName() + ": " + safeMessage(error), elapsed(started), List.of()));
        }
    }

    /** 启动检查：别名不存在或为空索引时从 MySQL 全量重建；已有数据不覆盖。 */
    public synchronized MetricSyncReport initializeForStartup() {
        MetricSyncReport init = initialize();
        if (!init.success()) {
            return init;
        }
        List<String> current = indices.aliasIndices(alias());
        if (current.isEmpty() || current.stream().allMatch(index -> indices.count(index) == 0)) {
            return rebuildAll();
        }
        return init;
    }

    /** 全量重建：MySQL 未删除指标写入新物理索引，核对数量和失败项后切换别名。 */
    public synchronized MetricSyncReport rebuildAll() {
        long started = System.nanoTime();
        String alias = alias();
        String physical = newPhysicalName();
        List<AiMetric> rows = List.of();
        try {
            if (indices.indexExists(alias) && !indices.aliasExists(alias)) {
                return trackFailure(new MetricSyncReport("rebuild", alias, null, 0, 0, 0, List.of(),
                        "存在同名实体索引而非别名，无法安全切换新索引", elapsed(started), List.of()));
            }
            rows = mapper.selectAllNotDeleted();
            indices.createIndex(physical, MetricIndexSchema.DEFINITION);
            List<SearchDocumentService.IndexedDocument> items = new ArrayList<>(rows.size());
            for (AiMetric row : rows) {
                items.add(new SearchDocumentService.IndexedDocument(String.valueOf(row.getId()),
                        AiMetricConverter.document(row), versionOf(row)));
            }
            SearchDocumentService.BulkResult bulk = documents.bulkIndex(physical, items, true);
            List<MetricSyncReport.Failure> failed = failuresOf(bulk, "index");
            long count = indices.count(physical);
            if (!failed.isEmpty() || count != rows.size()) {
                String reason = failed.isEmpty()
                        ? "重建后数量不一致：MySQL=" + rows.size() + "，ES=" + count
                        : "重建存在写入失败项：" + failed.size();
                cleanupNewIndex(physical);
                remember(failed);
                return trackFailure(new MetricSyncReport("rebuild", alias, physical, rows.size(),
                        rows.size() - failed.size(), 0, failed, reason, elapsed(started), List.of()));
            }
            List<String> oldIndices = indices.aliasIndices(alias);
            indices.switchAlias(alias, physical, oldIndices);
            indices.refresh(alias);
            failures.clear();
            lastActionFailure = null;
            for (String old : oldIndices) {
                if (!old.equals(physical)) {
                    try {
                        indices.deleteIndex(old);
                    } catch (RuntimeException error) {
                        log.warn("旧指标索引删除失败 index={} errorType={}", old, error.getClass().getSimpleName());
                    }
                }
            }
            return new MetricSyncReport("rebuild", alias, physical, rows.size(), rows.size(), 0,
                    List.of(), null, elapsed(started), oldIndices);
        } catch (RuntimeException error) {
            log.warn("指标索引全量重建失败 alias={} errorType={}", alias, error.getClass().getSimpleName());
            cleanupNewIndex(physical);
            return trackFailure(new MetricSyncReport("rebuild", alias, physical, rows.size(), 0, 0, List.of(),
                    error.getClass().getSimpleName() + ": " + safeMessage(error), elapsed(started), List.of()));
        }
    }

    /** 按 ID 批量同步：未删除记录写入最新状态和版本，删除或不存在记录从 ES 移除。 */
    public synchronized MetricSyncReport syncByIds(Collection<Long> ids) {
        long started = System.nanoTime();
        String alias = alias();
        List<Long> targets = normalizeIds(ids);
        if (targets.isEmpty()) {
            return new MetricSyncReport("sync", alias, null, 0, 0, 0, List.of(), null, elapsed(started), List.of());
        }
        try {
            ensureAliasReady();
            List<AiMetric> rows = mapper.selectAnyByIds(targets);
            Map<Long, AiMetric> byId = new LinkedHashMap<>();
            for (AiMetric row : rows) {
                byId.put(row.getId(), row);
            }
            List<SearchDocumentService.IndexedDocument> writes = new ArrayList<>();
            List<String> deletes = new ArrayList<>();
            for (Long id : targets) {
                AiMetric row = byId.get(id);
                if (row == null || AiMetricConverter.isDeleted(row)) {
                    deletes.add(String.valueOf(id));
                } else {
                    writes.add(new SearchDocumentService.IndexedDocument(String.valueOf(id),
                            AiMetricConverter.document(row), versionOf(row)));
                }
            }
            SearchDocumentService.BulkResult writeResult = documents.bulkIndex(alias, writes, false);
            SearchDocumentService.BulkResult deleteResult = documents.bulkDelete(alias, deletes, true);
            if (!writes.isEmpty()) {
                documents.refresh(alias);
            }
            List<MetricSyncReport.Failure> writeFailures = failuresOf(writeResult, "index");
            List<MetricSyncReport.Failure> deleteFailures = failuresOf(deleteResult, "delete");
            List<MetricSyncReport.Failure> failed = new ArrayList<>(writeFailures);
            failed.addAll(deleteFailures);
            failures.keySet().removeAll(targets);
            remember(failed);
            int succeeded = targets.size() - failed.size();
            int deleted = Math.max(0, deletes.size() - deleteFailures.size());
            return new MetricSyncReport("sync", alias, null, targets.size(), succeeded, deleted,
                    List.copyOf(failed), null, elapsed(started), List.of());
        } catch (RuntimeException error) {
            log.warn("指标增量同步失败 alias={} ids={} errorType={}", alias, targets.size(),
                    error.getClass().getSimpleName());
            String reason = error.getClass().getSimpleName() + ": " + safeMessage(error);
            List<MetricSyncReport.Failure> failed = new ArrayList<>();
            for (Long id : targets) {
                failed.add(new MetricSyncReport.Failure(id, String.valueOf(id), "sync", reason));
            }
            remember(failed);
            return new MetricSyncReport("sync", alias, null, targets.size(), 0, 0, failed, reason,
                    elapsed(started), List.of());
        }
    }

    /** 停用同步：按 ID 重新读取 MySQL 并把停用和版本写入 ES。 */
    public MetricSyncReport syncDisabled(Collection<Long> ids) {
        return syncByIds(ids);
    }

    /** 删除同步：只移除 MySQL 中已逻辑删除或不存在的文档。 */
    public synchronized MetricSyncReport syncDeleted(Collection<Long> ids) {
        long started = System.nanoTime();
        String alias = alias();
        List<Long> targets = normalizeIds(ids);
        if (targets.isEmpty()) {
            return new MetricSyncReport("delete", alias, null, 0, 0, 0, List.of(), null, elapsed(started), List.of());
        }
        try {
            ensureAliasReady();
            List<AiMetric> rows = mapper.selectAnyByIds(targets);
            Map<Long, AiMetric> byId = new LinkedHashMap<>();
            for (AiMetric row : rows) {
                byId.put(row.getId(), row);
            }
            List<String> deletes = new ArrayList<>();
            List<MetricSyncReport.Failure> rejected = new ArrayList<>();
            for (Long id : targets) {
                AiMetric row = byId.get(id);
                if (row == null || AiMetricConverter.isDeleted(row)) {
                    deletes.add(String.valueOf(id));
                } else {
                    rejected.add(new MetricSyncReport.Failure(id, String.valueOf(id), "delete",
                            "指标尚未在 MySQL 标记删除，拒绝只删 ES 文档"));
                }
            }
            SearchDocumentService.BulkResult result = documents.bulkDelete(alias, deletes, true);
            List<MetricSyncReport.Failure> deleteFailures = failuresOf(result, "delete");
            List<MetricSyncReport.Failure> failed = new ArrayList<>(deleteFailures);
            failed.addAll(rejected);
            failures.keySet().removeAll(targets);
            remember(failed);
            int succeeded = Math.max(0, targets.size() - failed.size());
            int deleted = Math.max(0, deletes.size() - deleteFailures.size());
            return new MetricSyncReport("delete", alias, null, targets.size(), succeeded, deleted,
                    failed, null, elapsed(started), List.of());
        } catch (RuntimeException error) {
            String reason = error.getClass().getSimpleName() + ": " + safeMessage(error);
            List<MetricSyncReport.Failure> failed = new ArrayList<>();
            for (Long id : targets) {
                failed.add(new MetricSyncReport.Failure(id, String.valueOf(id), "delete", reason));
            }
            remember(failed);
            return new MetricSyncReport("delete", alias, null, targets.size(), 0, 0, failed, reason,
                    elapsed(started), List.of());
        }
    }

    /** 重试最近失败：整批初始化/重建失败优先重试，否则按失败指标 ID 增量同步。 */
    public MetricSyncReport retryFailed() {
        MetricSyncReport actionFailure = lastActionFailure;
        if (actionFailure != null) {
            if ("initialize".equals(actionFailure.action())) {
                return initializeForStartup();
            }
            if ("rebuild".equals(actionFailure.action())) {
                return rebuildAll();
            }
        }
        Set<Long> ids = new LinkedHashSet<>();
        for (MetricSyncReport.Failure failure : failures.values()) {
            if (failure.id() != null) {
                ids.add(failure.id());
            }
        }
        if (ids.isEmpty()) {
            return new MetricSyncReport("retry", alias(), null, 0, 0, 0, List.of(), null, 0, List.of());
        }
        return syncByIds(ids);
    }

    /** 当前失败记录快照。 */
    public List<MetricSyncReport.Failure> failures() {
        return List.copyOf(failures.values());
    }

    /** 最近一次初始化或全量重建的整体失败报告；成功后为 null。 */
    public MetricSyncReport lastActionFailure() {
        return lastActionFailure;
    }

    private MetricSyncReport trackFailure(MetricSyncReport report) {
        lastActionFailure = report;
        return report;
    }

    private void clearActionFailure(String action) {
        MetricSyncReport current = lastActionFailure;
        if (current != null && action.equals(current.action())) {
            lastActionFailure = null;
        }
    }

    private void ensureAliasReady() {
        if (!indices.aliasExists(alias())) {
            MetricSyncReport initialized = initialize();
            if (initialized.error() != null) {
                throw new IllegalStateException(initialized.error());
            }
        }
    }

    private List<MetricSyncReport.Failure> failuresOf(SearchDocumentService.BulkResult bulk, String operation) {
        List<MetricSyncReport.Failure> result = new ArrayList<>();
        if (bulk == null) {
            return result;
        }
        for (SearchDocumentService.BulkFailure failure : bulk.failures()) {
            Long id = parseLong(failure.id());
            result.add(new MetricSyncReport.Failure(id, failure.id(), operation, failure.reason()));
        }
        return result;
    }

    private void remember(List<MetricSyncReport.Failure> failed) {
        if (failed == null) {
            return;
        }
        for (MetricSyncReport.Failure item : failed) {
            if (item.id() != null) {
                failures.put(item.id(), item);
            }
        }
        if (!failed.isEmpty()) {
            log.warn("指标索引同步失败项数量={} operation={}", failed.size(), failed.getFirst().operation());
        }
    }

    private void cleanupNewIndex(String physical) {
        try {
            indices.deleteIndex(physical);
        } catch (RuntimeException error) {
            log.warn("临时指标索引清理失败 index={} errorType={}", physical, error.getClass().getSimpleName());
        }
    }

    private String newPhysicalName() {
        return alias() + "_v" + System.currentTimeMillis() + "_" + PHYSICAL_SEQUENCE.incrementAndGet();
    }

    private static List<Long> normalizeIds(Collection<Long> ids) {
        if (ids == null) {
            return List.of();
        }
        Set<Long> unique = new LinkedHashSet<>();
        for (Long id : ids) {
            if (id != null) {
                unique.add(id);
            }
        }
        return List.copyOf(unique);
    }

    private static Long versionOf(AiMetric row) {
        return (long) (row.getVersion() == null ? 1 : row.getVersion());
    }

    private static Long parseLong(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(value.trim());
        } catch (NumberFormatException error) {
            return null;
        }
    }

    private static long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        if (message == null) {
            return error.getClass().getSimpleName();
        }
        return message.length() > 200 ? message.substring(0, 200) : message;
    }
}
