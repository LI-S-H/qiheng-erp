package com.qiheng.erp.ai.capability.knowledge.domain;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainDocumentMapper;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchIndexService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/** S12 别名轮换异常与 S14 清理幂等/锁互斥补充场景。 */
class DomainV2IndexScenarioTest {

    private static final String ALIAS = "v2_domain";
    private static final String V1 = ALIAS + "_v1";
    private final SearchIndexService indices = mock(SearchIndexService.class);
    private final SearchDocumentService documents = mock(SearchDocumentService.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final AiDomainDocumentMapper documentMapper = mock(AiDomainDocumentMapper.class);
    private DomainIndexService service;

    @BeforeEach
    void setup() throws Exception {
        var props = mock(AiDomainKnowledgeProperties.class, RETURNS_DEEP_STUBS);
        when(props.indexName()).thenReturn(ALIAS);
        when(props.embedding().dimensions()).thenReturn(1024);
        when(documents.bulkIndex(anyString(), anyList(), eq(true)))
                .thenReturn(new SearchDocumentService.BulkResult(0, List.of()));
        when(documents.bulkIndex(anyString(), anyList(), eq(false)))
                .thenReturn(new SearchDocumentService.BulkResult(0, List.of()));
        when(indices.getMapping(anyString())).thenReturn(mapper.createObjectNode()
                .set("test", mapper.readTree(DomainIndexSchema.DEFINITION)));
        when(indices.count(anyString())).thenReturn(0L);
        when(indices.aliasIndices(ALIAS)).thenReturn(List.of(V1));
        when(indices.aliasIndices(ALIAS + "_previous")).thenReturn(List.of());
        when(documentMapper.selectPageAfter(org.mockito.ArgumentMatchers.anyLong(), org.mockito.ArgumentMatchers.anyInt()))
                .thenReturn(List.of());
        service = new DomainIndexService(props, documentMapper, null, indices, documents, null, null, null, mapper);
    }

    @Test
    void s12ThirdVersionTakesOverDuringSwitchFailureNoOverwriteNoDelete() {
        String third = ALIAS + "_v3";
        when(indices.aliasIndices(ALIAS)).thenReturn(List.of(V1)).thenReturn(List.of(third));
        doThrow(new IllegalStateException("timeout")).when(indices)
                .rotateAliases(eq(ALIAS), anyString(), eq(V1), eq(ALIAS + "_previous"), isNull());
        var result = service.rebuildAll();
        assertThat(result.success()).isFalse();
        assertThat(result.error()).contains("timeout");
        // 第三版本已经接管：不得再用旧 current 重试覆盖，也不得删除新索引或第三版本索引。
        verify(indices, times(1)).rotateAliases(eq(ALIAS), anyString(), eq(V1), eq(ALIAS + "_previous"), isNull());
        verify(indices, never()).deleteIndex(anyString());
        verify(indices, never()).deleteIndex(third);
    }

    @Test
    void s12OldBindingUnchangedRetriesOnlyOnceThenStopsWithoutDelete() {
        doThrow(new IllegalStateException("timeout-1"))
                .doThrow(new IllegalStateException("timeout-2"))
                .when(indices).rotateAliases(eq(ALIAS), anyString(), eq(V1), eq(ALIAS + "_previous"), isNull());
        var result = service.rebuildAll();
        assertThat(result.success()).isFalse();
        verify(indices, times(2)).rotateAliases(eq(ALIAS), anyString(), eq(V1), eq(ALIAS + "_previous"), isNull());
        verify(indices, never()).deleteIndex(anyString());
    }

    @Test
    void s14UuidChangeBetweenScansSkipsDeleteAndStableOrphanIsDeleted() {
        String unstable = ALIAS + "_v2";
        String stable = ALIAS + "_v3";
        ObjectNode first = mapper.createObjectNode();
        ObjectNode current = first.putObject(V1);
        current.putObject("aliases").putObject(ALIAS);
        current.putObject("settings").putObject("index").put("uuid", "current-uuid").put("creation_date", 1L);
        current.putObject("mappings").putObject("_meta").put("managed_by", "erp-domain-rag");
        ObjectNode unstable1 = first.putObject(unstable);
        unstable1.putObject("aliases");
        unstable1.putObject("settings").putObject("index").put("uuid", "u-1").put("creation_date", 1L);
        unstable1.putObject("mappings").putObject("_meta").put("managed_by", "erp-domain-rag");
        ObjectNode stableNode = first.putObject(stable);
        stableNode.putObject("aliases");
        stableNode.putObject("settings").putObject("index").put("uuid", "stable-uuid").put("creation_date", 1L);
        stableNode.putObject("mappings").putObject("_meta").put("managed_by", "erp-domain-rag");
        ObjectNode second = first.deepCopy();
        second.withObject("/" + unstable + "/settings/index").put("uuid", "u-2");
        when(indices.indexMetadata(ALIAS + "_v")).thenReturn(first).thenReturn(second);
        var job = new DomainIndexCleanupJob(service, indices, 7200000);
        job.clean();
        verify(indices, never()).deleteIndex(unstable);
        verify(indices, times(1)).deleteIndex(stable);
    }

    @Test
    void s14CurrentAliasMissingOrMetadataFailureOrDeleteFailureSkipsAndRetries() {
        var job = new DomainIndexCleanupJob(service, indices, 7200000);
        // 当前别名缺失：不确定时跳过，不读取元数据、不删除
        when(indices.aliasIndices(ALIAS)).thenReturn(List.of());
        job.clean();
        verify(indices, never()).indexMetadata(anyString());
        verify(indices, never()).deleteIndex(anyString());

        // 读元数据失败：本轮跳过
        when(indices.aliasIndices(ALIAS)).thenReturn(List.of(V1));
        when(indices.indexMetadata(ALIAS + "_v")).thenThrow(new IllegalStateException("metadata failure"));
        job.clean();
        verify(indices, never()).deleteIndex(anyString());

        // 删除异常后下轮重新核对并成功恢复
        String stale = ALIAS + "_v7";
        ObjectNode root = mapper.createObjectNode();
        ObjectNode cur = root.putObject(V1);
        cur.putObject("aliases").putObject(ALIAS);
        cur.putObject("settings").putObject("index").put("uuid", "current-uuid").put("creation_date", 1L);
        cur.putObject("mappings").putObject("_meta").put("managed_by", "erp-domain-rag");
        ObjectNode staleNode = root.putObject(stale);
        staleNode.putObject("aliases");
        staleNode.putObject("settings").putObject("index").put("uuid", "stale-uuid").put("creation_date", 1L);
        staleNode.putObject("mappings").putObject("_meta").put("managed_by", "erp-domain-rag");
        org.mockito.Mockito.doReturn(root).when(indices).indexMetadata(ALIAS + "_v");
        doThrow(new IllegalStateException("delete failed")).doNothing().when(indices).deleteIndex(stale);
        job.clean();
        verify(indices, times(1)).deleteIndex(stale);
        job.clean();
        verify(indices, times(2)).deleteIndex(stale);
    }

    @Test
    void s14CleanupDuringRebuildWriteLockIsSkippedThenWorksAfterRelease() throws Exception {
        CountDownLatch createEntered = new CountDownLatch(1);
        CountDownLatch releaseCreate = new CountDownLatch(1);
        doAnswer(invocation -> {
            createEntered.countDown();
            assertThat(releaseCreate.await(5, TimeUnit.SECONDS)).isTrue();
            return null;
        }).when(indices).createIndex(anyString(), anyString());
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<DomainSyncReport> rebuild = executor.submit(service::rebuildAll);
            assertThat(createEntered.await(5, TimeUnit.SECONDS)).isTrue();
            var job = new DomainIndexCleanupJob(service, indices, 7200000);
            long started = System.nanoTime();
            job.clean();
            // 重建写锁持有期间清理直接跳过，不阻塞也在清理线程读取/删除任何索引。
            assertThat((System.nanoTime() - started) / 1_000_000).isLessThan(1500);
            verify(indices, never()).indexMetadata(anyString());
            verify(indices, never()).deleteIndex(anyString());
            releaseCreate.countDown();
            assertThat(rebuild.get(5, TimeUnit.SECONDS).success()).isTrue();
            // 释放锁后下一轮清理可正常执行
            when(indices.indexMetadata(ALIAS + "_v")).thenReturn(mapper.createObjectNode());
            job.clean();
            verify(indices, times(1)).indexMetadata(ALIAS + "_v");
        } finally {
            releaseCreate.countDown();
            executor.shutdownNow();
        }
    }
}
