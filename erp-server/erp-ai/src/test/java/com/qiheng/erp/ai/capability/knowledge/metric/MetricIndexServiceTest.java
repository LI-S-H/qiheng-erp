package com.qiheng.erp.ai.capability.knowledge.metric;

import com.qiheng.erp.ai.infrastructure.config.properties.AiMetricProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiMetric;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiMetricMapper;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchIndexService;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;

import java.util.Collection;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyCollection;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** 不依赖真实 ES/MySQL 的指标索引重建、清理、同步与重试边界单测。 */
class MetricIndexServiceTest {

    private static final String ALIAS = "ai_metric_test";

    private final AiMetricMapper mapper = mock(AiMetricMapper.class);
    private final SearchIndexService indices = mock(SearchIndexService.class);
    private final SearchDocumentService documents = mock(SearchDocumentService.class);
    private final AiMetricProperties properties = new AiMetricProperties(true, ALIAS, 10,
            5f, 4f, 3f, 1f, 2, 20, 12000, 30, 3, true, 256, 5000, null,
                new AiMetricProperties.Fusion(5, 0.5, 0.3, 0.2, 0.0, 0.7, 4), false);
    private final MetricIndexService service = new MetricIndexService(mapper, indices, documents, properties);

    @Test
    void rebuildCountMismatchCleansTempIndexAndKeepsOldAlias() {
        when(mapper.selectAllNotDeleted()).thenReturn(List.of(metric(1, "warehouse", 1, 1, 0),
                metric(2, "warehouse", 1, 1, 0)));
        when(documents.bulkIndex(anyString(), anyList(), eq(true)))
                .thenReturn(new SearchDocumentService.BulkResult(2, List.of()));
        when(indices.count(anyString())).thenReturn(1L);

        MetricSyncReport report = service.rebuildAll();

        assertThat(report.success()).isFalse();
        assertThat(report.error()).contains("数量不一致", "MySQL=2", "ES=1");
        assertThat(report.previousIndices()).isEmpty();
        ArgumentCaptor<String> physical = ArgumentCaptor.forClass(String.class);
        verify(indices).createIndex(physical.capture(), anyString());
        assertThat(report.physicalIndex()).isEqualTo(physical.getValue());
        verify(indices).deleteIndex(physical.getValue());
        verify(indices, never()).switchAlias(anyString(), anyString(), anyList());
        verify(indices, never()).refresh(anyString());
    }

    @Test
    void rebuildFailureRecordsItemCleanupAndActionRetryRebuildsAgain() {
        AiMetric first = metric(1, "warehouse", 1, 1, 0);
        AiMetric second = metric(2, "warehouse", 1, 1, 0);
        when(mapper.selectAllNotDeleted()).thenReturn(List.of(first, second));
        when(documents.bulkIndex(anyString(), anyList(), eq(true)))
                .thenReturn(new SearchDocumentService.BulkResult(2, List.of(
                                new SearchDocumentService.BulkFailure("2", "version_conflict: conflict"))),
                        new SearchDocumentService.BulkResult(2, List.of()));
        when(indices.count(anyString())).thenReturn(1L, 2L);

        MetricSyncReport failed = service.rebuildAll();

        assertThat(failed.success()).isFalse();
        assertThat(failed.error()).contains("重建存在写入失败项：1");
        assertThat(failed.failures()).singleElement().satisfies(item -> {
            assertThat(item.id()).isEqualTo(2L);
            assertThat(item.operation()).isEqualTo("index");
            assertThat(item.reason()).contains("version_conflict");
        });
        assertThat(service.failures()).extracting(MetricSyncReport.Failure::id).containsExactly(2L);
        assertThat(service.lastActionFailure()).isSameAs(failed);
        ArgumentCaptor<String> physical = ArgumentCaptor.forClass(String.class);
        verify(indices).createIndex(physical.capture(), anyString());
        verify(indices).deleteIndex(physical.getValue());
        verify(indices, never()).switchAlias(anyString(), anyString(), anyList());

        MetricSyncReport retried = service.retryFailed();

        assertThat(retried.action()).isEqualTo("rebuild");
        assertThat(retried.success()).as(String.valueOf(retried.error())).isTrue();
        assertThat(retried.total()).isEqualTo(2);
        assertThat(service.failures()).isEmpty();
        assertThat(service.lastActionFailure()).isNull();
        verify(indices, org.mockito.Mockito.times(2)).createIndex(anyString(), anyString());
        verify(indices).switchAlias(eq(ALIAS), anyString(), anyList());
    }

    @Test
    void syncByIdsRecordsFailureItemsAndRetryFailedReSyncsThem() {
        when(indices.aliasExists(ALIAS)).thenReturn(true);
        when(mapper.selectAnyByIds(anyCollection())).thenReturn(List.of(metric(2, "warehouse", 1, 2, 0)));
        when(documents.bulkIndex(eq(ALIAS), anyList(), eq(false)))
                .thenThrow(new IllegalStateException("boom"))
                .thenReturn(new SearchDocumentService.BulkResult(1, List.of()));
        when(documents.bulkDelete(eq(ALIAS), anyList(), eq(true)))
                .thenReturn(new SearchDocumentService.BulkResult(0, List.of()));

        MetricSyncReport failed = service.syncByIds(List.of(2L));

        assertThat(failed.success()).isFalse();
        assertThat(failed.failures()).singleElement().satisfies(item -> {
            assertThat(item.id()).isEqualTo(2L);
            assertThat(item.operation()).isEqualTo("sync");
            assertThat(item.reason()).contains("IllegalStateException", "boom");
        });
        assertThat(service.failures()).extracting(MetricSyncReport.Failure::id).containsExactly(2L);

        MetricSyncReport retried = service.retryFailed();

        assertThat(retried.action()).isEqualTo("sync");
        assertThat(retried.success()).as(String.valueOf(retried.error())).isTrue();
        assertThat(retried.total()).isEqualTo(1);
        assertThat(service.failures()).isEmpty();
        ArgumentCaptor<Collection<Long>> ids = ArgumentCaptor.forClass(Collection.class);
        verify(mapper, org.mockito.Mockito.times(2)).selectAnyByIds(ids.capture());
        assertThat(ids.getAllValues().get(1)).containsExactly(2L);
    }

    @Test
    void successfulRebuildSwitchesAliasAndDeletesOldIndex() {
        when(mapper.selectAllNotDeleted()).thenReturn(List.of(metric(1, "warehouse", 1, 2, 0)));
        when(documents.bulkIndex(anyString(), anyList(), eq(true)))
                .thenReturn(new SearchDocumentService.BulkResult(1, List.of()));
        when(indices.count(anyString())).thenReturn(1L);
        when(indices.aliasIndices(ALIAS)).thenReturn(List.of("ai_metric_old"));

        MetricSyncReport report = service.rebuildAll();

        assertThat(report.success()).as(String.valueOf(report.error())).isTrue();
        ArgumentCaptor<String> physical = ArgumentCaptor.forClass(String.class);
        verify(indices).createIndex(physical.capture(), anyString());
        verify(indices).switchAlias(ALIAS, physical.getValue(), List.of("ai_metric_old"));
        verify(indices).refresh(ALIAS);
        verify(indices).deleteIndex("ai_metric_old");
        assertThat(report.previousIndices()).containsExactly("ai_metric_old");
        assertThat(report.physicalIndex()).isEqualTo(physical.getValue());
    }

    @Test
    void syncByIdsWritesActiveDeletesMissingOrDeletedAndRefreshes() {
        when(indices.aliasExists(ALIAS)).thenReturn(true);
        when(mapper.selectAnyByIds(anyCollection())).thenReturn(List.of(
                metric(1, "warehouse", 1, 2, 0),
                metric(2, "warehouse", 0, 3, 1)));
        when(documents.bulkIndex(eq(ALIAS), anyList(), eq(false)))
                .thenReturn(new SearchDocumentService.BulkResult(1, List.of()));
        when(documents.bulkDelete(eq(ALIAS), anyList(), eq(true)))
                .thenReturn(new SearchDocumentService.BulkResult(2, List.of(
                        new SearchDocumentService.BulkFailure("3", "HTTP 500"))));

        MetricSyncReport report = service.syncByIds(List.of(1L, 2L, 3L, 1L));

        assertThat(report.success()).isFalse();
        assertThat(report.total()).isEqualTo(3);
        assertThat(report.succeeded()).isEqualTo(2);
        assertThat(report.deleted()).isEqualTo(1);
        assertThat(report.failures()).singleElement().satisfies(item -> {
            assertThat(item.id()).isEqualTo(3L);
            assertThat(item.operation()).isEqualTo("delete");
            assertThat(item.reason()).contains("HTTP 500");
        });
        assertThat(service.failures()).extracting(MetricSyncReport.Failure::id).containsExactly(3L);
        ArgumentCaptor<List<SearchDocumentService.IndexedDocument>> writes =
                ArgumentCaptor.forClass(List.class);
        verify(documents).bulkIndex(eq(ALIAS), writes.capture(), eq(false));
        assertThat(writes.getValue()).singleElement().satisfies(doc -> {
            assertThat(doc.id()).isEqualTo("1");
            assertThat(doc.version()).isEqualTo(2L);
        });
        ArgumentCaptor<List<String>> deletes = ArgumentCaptor.forClass(List.class);
        verify(documents).bulkDelete(eq(ALIAS), deletes.capture(), eq(true));
        assertThat(deletes.getValue()).containsExactly("2", "3");
        verify(documents).refresh(ALIAS);
    }

    @Test
    void syncDisabledWritesDisabledStatusWithNewVersion() {
        when(indices.aliasExists(ALIAS)).thenReturn(true);
        when(mapper.selectAnyByIds(anyCollection())).thenReturn(List.of(metric(1, "warehouse", 0, 4, 0)));
        when(documents.bulkIndex(eq(ALIAS), anyList(), eq(false)))
                .thenReturn(new SearchDocumentService.BulkResult(1, List.of()));
        when(documents.bulkDelete(eq(ALIAS), anyList(), eq(true)))
                .thenReturn(new SearchDocumentService.BulkResult(0, List.of()));

        MetricSyncReport report = service.syncDisabled(List.of(1L));

        assertThat(report.success()).isTrue();
        assertThat(report.total()).isEqualTo(1);
        ArgumentCaptor<List<SearchDocumentService.IndexedDocument>> writes =
                ArgumentCaptor.forClass(List.class);
        verify(documents).bulkIndex(eq(ALIAS), writes.capture(), eq(false));
        assertThat(writes.getValue()).singleElement().satisfies(doc -> {
            assertThat(((MetricDocument) doc.source()).status()).isZero();
            assertThat(((MetricDocument) doc.source()).version()).isEqualTo(4);
            assertThat(doc.version()).isEqualTo(4L);
        });
    }

    @Test
    void syncDeletedRejectsNotDeletedRowsAndDeletesMissingOnes() {
        when(indices.aliasExists(ALIAS)).thenReturn(true);
        when(mapper.selectAnyByIds(anyCollection())).thenReturn(List.of(
                metric(1, "warehouse", 1, 1, 0),
                metric(2, "warehouse", 1, 2, 1)));
        when(documents.bulkDelete(eq(ALIAS), anyList(), eq(true)))
                .thenReturn(new SearchDocumentService.BulkResult(2, List.of()));

        MetricSyncReport report = service.syncDeleted(List.of(1L, 2L, 3L));

        assertThat(report.success()).isFalse();
        assertThat(report.total()).isEqualTo(3);
        assertThat(report.succeeded()).isEqualTo(2);
        assertThat(report.deleted()).isEqualTo(2);
        assertThat(report.failures()).singleElement().satisfies(item -> {
            assertThat(item.id()).isEqualTo(1L);
            assertThat(item.operation()).isEqualTo("delete");
            assertThat(item.reason()).contains("尚未在 MySQL 标记删除");
        });
        ArgumentCaptor<List<String>> deletes = ArgumentCaptor.forClass(List.class);
        verify(documents).bulkDelete(eq(ALIAS), deletes.capture(), eq(true));
        assertThat(deletes.getValue()).containsExactly("2", "3");
    }

    @Test
    void initializeReturnsExistingAliasAndRejectsSameNameEntityIndex() {
        when(indices.aliasExists(ALIAS)).thenReturn(true);
        when(indices.aliasIndices(ALIAS)).thenReturn(List.of("ai_metric_v1"));

        MetricSyncReport existing = service.initialize();

        assertThat(existing.success()).isTrue();
        assertThat(existing.physicalIndex()).isEqualTo("ai_metric_v1");
        assertThat(existing.previousIndices()).containsExactly("ai_metric_v1");
        verify(indices, never()).createIndex(anyString(), anyString());

        AiMetricMapper conflictMapper = mock(AiMetricMapper.class);
        SearchIndexService conflictIndices = mock(SearchIndexService.class);
        SearchDocumentService conflictDocuments = mock(SearchDocumentService.class);
        when(conflictIndices.aliasExists(ALIAS)).thenReturn(false);
        when(conflictIndices.indexExists(ALIAS)).thenReturn(true);
        MetricIndexService conflict = new MetricIndexService(conflictMapper, conflictIndices,
                conflictDocuments, properties);
        MetricSyncReport rejected = conflict.initialize();
        assertThat(rejected.success()).isFalse();
        assertThat(rejected.error()).contains("同名实体索引");
        verify(conflictIndices, never()).createIndex(anyString(), anyString());
    }

    @Test
    void initializeForStartupRebuildsEmptyExistingAlias() {
        when(indices.aliasExists(ALIAS)).thenReturn(true);
        when(indices.aliasIndices(ALIAS)).thenReturn(List.of("ai_metric_old"));
        when(indices.count(anyString())).thenReturn(0L, 1L);
        when(mapper.selectAllNotDeleted()).thenReturn(List.of(metric(1, "warehouse", 1, 1, 0)));
        when(documents.bulkIndex(anyString(), anyList(), eq(true)))
                .thenReturn(new SearchDocumentService.BulkResult(1, List.of()));

        MetricSyncReport report = service.initializeForStartup();

        assertThat(report.action()).isEqualTo("rebuild");
        assertThat(report.success()).as(String.valueOf(report.error())).isTrue();
        assertThat(report.total()).isEqualTo(1);
        verify(indices).switchAlias(eq(ALIAS), anyString(), eq(List.of("ai_metric_old")));
        verify(documents).bulkIndex(anyString(), anyList(), anyBoolean());
    }

    private static AiMetric metric(long id, String moduleCode, int status, int version, int deleted) {
        return new AiMetric().setId(id).setName("指标" + id).setAliases(List.of())
                .setKeywords(List.of()).setDescription("定义").setFormula("公式")
                .setDependencies(List.of()).setRequirements(List.of()).setUnit("件")
                .setModuleCode(moduleCode).setStatus(status).setVersion(version).setDeleted(deleted);
    }
}
