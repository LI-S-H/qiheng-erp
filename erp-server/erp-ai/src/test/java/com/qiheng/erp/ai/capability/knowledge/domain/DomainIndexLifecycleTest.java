package com.qiheng.erp.ai.capability.knowledge.domain;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiDomainDocument;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainDocumentMapper;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchIndexService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.junit.jupiter.api.Assertions.assertTimeoutPreemptively;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DomainIndexLifecycleTest {
    private static final String ALIAS = "test_domain";
    private static final String V1 = ALIAS + "_v1";
    private final SearchIndexService indices = mock(SearchIndexService.class);
    private final ObjectMapper mapper = new ObjectMapper();
    private final AiDomainDocumentMapper documentsMapper = mock(AiDomainDocumentMapper.class);
    private DomainIndexService service;

    @BeforeEach
    void setup() throws Exception {
        var props = mock(AiDomainKnowledgeProperties.class, RETURNS_DEEP_STUBS);
        when(props.indexName()).thenReturn(ALIAS);
        when(props.embedding().dimensions()).thenReturn(1024);
        var documents = mock(SearchDocumentService.class);
        when(documents.bulkIndex(anyString(), anyList(), eq(true)))
                .thenReturn(new SearchDocumentService.BulkResult(0, List.of()));
        when(indices.getMapping(anyString())).thenReturn(mapper.createObjectNode()
                .set("test", mapper.readTree(DomainIndexSchema.DEFINITION)));
        when(indices.aliasIndices(ALIAS)).thenReturn(List.of(V1));
        service = new DomainIndexService(props, documentsMapper, null, indices,
                documents, null, null, null, mapper);
    }

    @Test
    void timeoutAfterSuccessfulSwitchKeepsPublishedIndex() {
        var current = new AtomicReference<>(V1);
        when(indices.aliasIndices(ALIAS)).thenAnswer(call -> List.of(current.get()));
        when(indices.aliasIndices(ALIAS + "_previous")).thenAnswer(call ->
                V1.equals(current.get()) ? List.of() : List.of(V1));
        doAnswer(call -> {
            current.set(call.getArgument(1));
            throw new IllegalStateException("响应丢失");
        }).when(indices).rotateAliases(eq(ALIAS), anyString(), eq(V1), eq(ALIAS + "_previous"), isNull());
        var result = service.rebuildAll();
        verify(indices, never()).deleteIndex(anyString());
        assertThat(result.success()).isTrue();
    }

    @Test
    void retriesOnceOnlyWhenBindingsUnchanged() {
        doThrow(new IllegalStateException("timeout")).doNothing().when(indices)
                .rotateAliases(eq(ALIAS), anyString(), eq(V1), eq(ALIAS + "_previous"), isNull());
        assertThat(service.rebuildAll().success()).isTrue();
        verify(indices, times(2)).rotateAliases(eq(ALIAS), anyString(), eq(V1), eq(ALIAS + "_previous"), isNull());
        verify(indices, never()).deleteIndex(anyString());
    }

    @Test
    void ambiguousSwitchDoesNotRetryOrDelete() {
        when(indices.aliasIndices(ALIAS)).thenReturn(List.of(V1)).thenThrow(new IllegalStateException("offline"));
        doThrow(new IllegalStateException("timeout")).when(indices)
                .rotateAliases(eq(ALIAS), anyString(), eq(V1), eq(ALIAS + "_previous"), isNull());
        assertThat(service.rebuildAll().success()).isFalse();
        verify(indices).rotateAliases(eq(ALIAS), anyString(), eq(V1), eq(ALIAS + "_previous"), isNull());
        verify(indices, never()).deleteIndex(anyString());
    }

    @Test
    void cleanupRechecksAliasesAndRetriesOnlyOrphans() {
        var root = mapper.createObjectNode();
        for (int i = 1; i <= 7; i++) {
            var node = root.putObject(ALIAS + "_v" + i);
            node.putObject("aliases");
            node.putObject("settings").putObject("index").put("uuid", "id" + i)
                    .put("creation_date", i == 4 ? System.currentTimeMillis() : 1L);
            if (i != 5) {
                node.putObject("mappings").putObject("_meta").put("managed_by", "erp-domain-rag");
            }
        }
        root.withObject("/test_domain_v1/aliases").putObject(ALIAS);
        root.withObject("/test_domain_v2/aliases").putObject(ALIAS + "_previous");
        root.withObject("/test_domain_v3/aliases").putObject("other");
        var changed = root.deepCopy();
        changed.withObject("/test_domain_v6/aliases").putObject("rescued");
        when(indices.aliasIndices(ALIAS + "_previous")).thenReturn(List.of(ALIAS + "_v2"));
        when(indices.indexMetadata(ALIAS + "_v")).thenReturn(root).thenReturn(changed);
        String stale = ALIAS + "_v7";
        doThrow(new IllegalStateException("offline")).doNothing().when(indices).deleteIndex(stale);
        var job = new DomainIndexCleanupJob(service, indices, 7200000);
        job.clean();
        job.clean();
        changed.remove(stale);
        job.clean();
        verify(indices, times(2)).deleteIndex(stale);
        verify(indices, times(2)).deleteIndex(anyString());
    }

    @Test
    void firstSyncDoesNotUpgradeReadLockWhenAliasMissing() {
        when(documentsMapper.selectAnyById(1L)).thenReturn(new AiDomainDocument().setId(1L).setVersion(1));
        when(indices.aliasExists(ALIAS)).thenReturn(false);
        when(indices.indexExists(ALIAS)).thenReturn(true);
        assertTimeoutPreemptively(Duration.ofSeconds(3), () -> {
            assertThat(service.syncDocument(1, 1).error()).contains("同名实体索引");
        });
    }
}
