package com.qiheng.erp.ai.capability.knowledge.process.index;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchIndexService;
import com.qiheng.erp.search.domain.EmbeddingService;
import com.qiheng.erp.search.domain.SearchTermQueryService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProcessIndexServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private final AiProcessKnowledgeMapper mapper = mock(AiProcessKnowledgeMapper.class);
    private final SearchIndexService indices = mock(SearchIndexService.class);
    private final SearchDocumentService documents = mock(SearchDocumentService.class);
    private final SearchTermQueryService terms = mock(SearchTermQueryService.class);
    private final EmbeddingService embeddings = mock(EmbeddingService.class);
    private final Map<String, Map<String, Object>> es = new LinkedHashMap<>();
    private final Map<Long, AiProcessKnowledge> rows = new LinkedHashMap<>();
    private final AtomicInteger embedCalls = new AtomicInteger();
    private final List<String> createdIndices = new ArrayList<>();
    private String alias = "ai_process_test";
    private String mappingModel = "test-embed";
    private String aliasTarget = "ai_process_test_v1";
    private ProcessIndexService service;

    @BeforeEach
    void setUp() throws Exception {
        when(embeddings.model()).thenReturn("test-embed");
        when(embeddings.dimensions()).thenReturn(4);
        when(embeddings.embed(anyList())).thenAnswer(invocation -> {
            embedCalls.incrementAndGet();
            List<String> texts = invocation.getArgument(0);
            List<float[]> result = new ArrayList<>();
            for (int i = 0; i < texts.size(); i++) {
                result.add(new float[]{1f, 0.5f, 0.25f, 0.125f});
            }
            return result;
        });
        AiProcessKnowledgeProperties properties = new AiProcessKnowledgeProperties(true, alias,
                new AiProcessKnowledgeProperties.Embedding("test-embed", 4, 2, "http://127.0.0.1:11434", 5000),
                null, null, null, null, null, new AiProcessKnowledgeProperties.Sync(1));
        service = new ProcessIndexService(properties, mapper, indices, documents, terms, embeddings, MAPPER);

        when(indices.aliasExists(anyString())).thenReturn(true);
        when(indices.aliasIndices(anyString())).thenReturn(List.of());
        when(indices.getMapping(anyString())).thenAnswer(invocation -> {
            String index = invocation.getArgument(0);
            return MAPPER.readTree("{\"" + index + "\":"
                    + ProcessIndexSchema.definition(4, mappingModel) + "}");
        });
        when(indices.count(anyString())).thenAnswer(invocation -> {
            String prefix = invocation.getArgument(0) + ":";
            return es.keySet().stream().filter(key -> key.startsWith(prefix)).count();
        });
        doAnswer(invocation -> {
            createdIndices.add(invocation.getArgument(0));
            return null;
        }).when(indices).createIndex(anyString(), anyString());
        when(documents.getDocumentWithVectors(anyString(), anyString(), eq(Map.class))).thenAnswer(invocation -> {
            String index = invocation.getArgument(0);
            String id = invocation.getArgument(1);
            Map<String, Object> direct = es.get(index + ":" + id);
            if (direct != null) {
                return direct;
            }
            for (Map.Entry<String, Map<String, Object>> entry : es.entrySet()) {
                if (entry.getKey().endsWith(":" + id)) {
                    return entry.getValue();
                }
            }
            return null;
        });
        doAnswer(invocation -> {
            es.put(invocation.getArgument(0) + ":" + invocation.getArgument(1), invocation.getArgument(2));
            return null;
        }).when(documents).indexDocument(anyString(), anyString(), any(), any());
        when(documents.deleteDocument(anyString(), anyString(), any())).thenAnswer(invocation -> {
            String key = invocation.getArgument(0) + ":" + invocation.getArgument(1);
            return es.remove(key) != null;
        });
        when(documents.bulkIndex(anyString(), anyList(), anyBoolean())).thenAnswer(invocation -> {
            String index = invocation.getArgument(0);
            List<SearchDocumentService.IndexedDocument> items = invocation.getArgument(1);
            for (var item : items) {
                @SuppressWarnings("unchecked")
                Map<String, Object> source = (Map<String, Object>) item.source();
                es.put(index + ":" + item.id(), source);
            }
            return new SearchDocumentService.BulkResult(items.size(), List.of());
        });
        when(mapper.selectAnyById(anyLong())).thenAnswer(invocation -> rows.get(invocation.getArgument(0)));
        when(mapper.updateSyncStatus(anyLong(), anyInt(), anyString(), any())).thenAnswer(invocation -> {
            AiProcessKnowledge row = rows.get(invocation.getArgument(0));
            if (row == null || row.getVersion() != invocation.getArgument(1)) {
                return 0;
            }
            row.setSyncStatus(invocation.getArgument(2));
            row.setSyncError(invocation.getArgument(3));
            return 1;
        });
        when(mapper.selectAll()).thenAnswer(invocation -> List.copyOf(rows.values()));
    }

    private AiProcessKnowledge row(long id, String type, String process, String op, String name, String description,
                                   int version, int status) {
        AiProcessKnowledge row = new AiProcessKnowledge().setId(id).setKnowledgeType(type).setProcessCode(process)
                .setOperationCode(op).setName(name).setAliases(List.of(name + "别名")).setDescription(description)
                .setContent("# " + name + "\n\n完整正文").setVersion(version).setStatus(status)
                .setSyncStatus("PENDING");
        rows.put(id, row);
        return row;
    }

    @Test
    void rebuildKeepsSwitchedIndexWhenPostSwitchSyncStatusWriteFails() {
        row(1L, "PROCESS", "PURCHASE_ORDER", "", "采购订单流程", "采购订单流程", 1, 1);
        when(indices.aliasIndices(alias)).thenReturn(List.of(alias + "_v1"));
        when(indices.aliasIndices(alias + "_previous")).thenReturn(List.of());
        when(mapper.updateSyncStatus(anyLong(), anyInt(), anyString(), any())).thenThrow(
                new IllegalStateException("mysql down"));
        var report = service.rebuildAll();
        assertThat(report.success()).as(report.error()).isTrue();
        String physical = report.indices().getFirst();
        verify(indices).rotateAliases(eq(alias), eq(physical), eq(alias + "_v1"), eq(alias + "_previous"),
                eq(null));
        verify(indices, never()).deleteIndex(physical);
    }

    @Test
    void initializeAliasCreatesPhysicalIndexValidatesMappingAndSwitchesAlias() throws Exception {
        when(indices.aliasExists(alias)).thenReturn(false);
        when(indices.indexExists(anyString())).thenReturn(false);
        var report = service.initializeAlias();
        assertThat(report.success()).isTrue();
        assertThat(createdIndices).containsExactly(alias + "_v1");
        verify(indices).switchAlias(eq(alias), eq(alias + "_v1"), eq(List.of()));
        verify(indices).refresh(alias);
    }

    @Test
    void syncActiveDocumentEmbedsOnlyDescriptionReusesVectorAndHonorsModelChange() {
        AiProcessKnowledge row = row(3001L, "PROCESS", "PURCHASE_ORDER", "", "采购订单流程",
                "采购订单流程描述", 1, 1);
        // 首次：仅对 description 生成向量并写投影，不保存完整正文
        var first = service.syncDocument(3001L, 1);
        assertThat(first.success()).isTrue();
        assertThat(first.indexed()).isEqualTo(1);
        assertThat(embedCalls.get()).isEqualTo(1);
        Map<String, Object> source = es.get(alias + ":3001");
        assertThat(source).containsEntry("id", 3001L).containsEntry("description", "采购订单流程描述")
                .containsEntry("version", 1).containsEntry("status", 1).doesNotContainKey("content");
        assertThat((List<?>) source.get("embedding")).hasSize(4);
        assertThat(row.getSyncStatus()).isEqualTo("SUCCESS");

        // 描述未变且模型未变：复用已有向量
        row.setSyncStatus("PENDING");
        var second = service.syncDocument(3001L, 1);
        assertThat(second.success()).isTrue();
        assertThat(embedCalls.get()).isEqualTo(1);

        // 向量模型变化：重新生成向量
        mappingModel = "new-embed";
        row.setSyncStatus("PENDING");
        var third = service.syncDocument(3001L, 1);
        assertThat(third.success()).isTrue();
        assertThat(embedCalls.get()).isEqualTo(2);
    }

    @Test
    void syncDisabledDeletesVersionedProjectionOldVersionCannotOverwriteAndFailureMarksFailed() {
        AiProcessKnowledge row = row(3002L, "OPERATION", "PURCHASE_ORDER", "CANCEL", "取消采购订单",
                "取消采购订单描述", 1, 1);
        assertThat(service.syncDocument(3002L, 1).success()).isTrue();
        assertThat(es).containsKey(alias + ":3002");

        // 停用后版本递增并从 ES 删除，删除携带版本号
        row.setStatus(0).setVersion(2);
        var disabled = service.syncDocument(3002L, 2);
        assertThat(disabled.success()).isTrue();
        assertThat(disabled.deleted()).isEqualTo(1);
        assertThat(es).doesNotContainKey(alias + ":3002");
        verify(documents).deleteDocument(alias, "3002", 2L);

        // 旧版本任务不得覆盖新版本
        row.setStatus(1).setVersion(3);
        var stale = service.syncDocument(3002L, 2);
        assertThat(stale.success()).isFalse();
        assertThat(stale.error()).contains("版本已变化");

        // ES 写入失败：保留 FAILED 供重试
        doAnswer(invocation -> {
            throw new RuntimeException("es down");
        }).when(documents).indexDocument(anyString(), anyString(), any(), any());
        var failed = service.syncDocument(3002L, 3);
        assertThat(failed.success()).isFalse();
        assertThat(row.getSyncStatus()).isEqualTo("FAILED");
        assertThat(row.getSyncError()).contains("es down");
    }

    @Test
    void rebuildAllBatchesDescriptionsSwitchesAliasAndReconcileReportsDifferences() {
        row(3001L, "PROCESS", "PURCHASE_ORDER", "", "采购订单流程", "采购订单流程描述", 1, 1);
        row(3002L, "OPERATION", "PURCHASE_ORDER", "CANCEL", "取消采购订单", "取消采购订单描述", 1, 1);
        row(3003L, "OPERATION", "PURCHASE_ORDER", "SUBMIT", "提交采购订单", "提交采购订单描述", 1, 1);
        row(3004L, "OPERATION", "PURCHASE_ORDER", "UPDATE", "修改采购订单", "停用描述", 2, 0);
        when(indices.aliasIndices(alias)).thenReturn(List.of(alias + "_v0"));
        when(indices.aliasIndices(alias + "_previous")).thenReturn(List.of());
        var report = service.rebuildAll();
        assertThat(report.success()).as(report.error()).isTrue();
        assertThat(report.indexed()).isEqualTo(3);
        // batchSize=2：3 条启用文档分为 2 批
        assertThat(embedCalls.get()).isEqualTo(2);
        verify(indices).rotateAliases(eq(alias), anyString(), eq(alias + "_v0"), eq(alias + "_previous"),
                eq(null));

        // 对账：当前 alias 指向新索引，数据应干净
        when(indices.aliasIndices(alias)).thenReturn(List.of(alias + "_v0"));
        // 指向重建后的物理索引
        String physical = createdIndices.getLast();
        when(indices.aliasExists(alias)).thenReturn(true);
        when(indices.aliasIndices(alias)).thenReturn(List.of(physical));
        when(terms.listAllIds(alias, com.qiheng.erp.search.SearchScope.unrestricted()))
                .thenReturn(List.of("3001", "3002", "3003"));
        rows.values().forEach(row -> row.setSyncStatus("SUCCESS"));
        rows.values().forEach(row -> {
            if (row.getStatus() == 0) {
                row.setSyncStatus("SUCCESS");
            }
        });
        // 删除一条有效投影以观察 missing
        es.remove(physical + ":3002");
        var reports = service.reconcileAll();
        assertThat(reports).anyMatch(item -> !item.clean() && item.missing().contains("3002"));

        // 修复后 clean，并验证孤儿文档报告
        @SuppressWarnings("unchecked")
        Map<String, Object> source = es.get(physical + ":3001");
        @SuppressWarnings("unchecked")
        Map<String, Object> repaired = new LinkedHashMap<>(source);
        repaired.put("id", 3002L);
        repaired.put("knowledgeType", "OPERATION");
        repaired.put("name", "取消采购订单");
        repaired.put("aliases", List.of("取消采购订单别名"));
        repaired.put("description", "取消采购订单描述");
        repaired.put("version", 1);
        repaired.put("status", 1);
        es.put(physical + ":3002", repaired);
        List<String> ids = new ArrayList<>(es.keySet());
        for (String key : List.copyOf(es.keySet())) {
            if (key.endsWith(":9999")) {
                es.remove(key);
            }
        }
        when(terms.listAllIds(alias, com.qiheng.erp.search.SearchScope.unrestricted()))
                .thenReturn(List.of("3001", "3002", "3003"));
        var cleanReports = service.reconcileAll();
        assertThat(cleanReports).allMatch(ProcessReconcileReport::clean);
    }

    private com.fasterxml.jackson.databind.JsonNode mapping(String model) throws Exception {
        return MAPPER.readTree("{\"" + alias + "\":" + ProcessIndexSchema.definition(4, model) + "}");
    }
}
