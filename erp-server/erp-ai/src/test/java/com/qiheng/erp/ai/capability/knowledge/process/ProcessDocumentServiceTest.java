package com.qiheng.erp.ai.capability.knowledge.process;

import com.qiheng.erp.ai.capability.knowledge.process.index.ProcessIndexService;
import com.qiheng.erp.ai.capability.knowledge.process.index.ProcessReconcileReport;
import com.qiheng.erp.ai.capability.knowledge.process.index.ProcessSyncReport;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessDocumentInput;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import org.junit.jupiter.api.Test;

import java.time.LocalDateTime;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyInt;
import static org.mockito.ArgumentMatchers.anyLong;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class ProcessDocumentServiceTest {

    private final AiProcessKnowledgeMapper mapper = mock(AiProcessKnowledgeMapper.class);
    private final ProcessIndexService index = mock(ProcessIndexService.class);
    private final AiProcessKnowledgeProperties properties = new AiProcessKnowledgeProperties(true,
            "ai_process_knowledge", null, null, null, null, null, null, new AiProcessKnowledgeProperties.Sync(1));
    private final ProcessDocumentService service = new ProcessDocumentService(properties, mapper, index);

    private ProcessDocumentInput input(String type, String op, String content) {
        return new ProcessDocumentInput(type, "PURCHASE_ORDER", op, "取消采购订单",
                List.of("撤销采购单"), "取消采购订单的操作目的、场景与限制", content);
    }

    private AiProcessKnowledge row(long id, int version, int status, String sync, String content) {
        return new AiProcessKnowledge().setId(id).setKnowledgeType("OPERATION").setProcessCode("PURCHASE_ORDER")
                .setOperationCode("CANCEL").setName("取消采购订单").setAliases(List.of("撤销采购单"))
                .setDescription("取消采购订单的操作目的、场景与限制")
                .setContent("# 取消采购订单\n\n正文").setVersion(version).setStatus(status).setSyncStatus(sync);
    }

    @Test
    void validatesFieldsMarkdownAndBusinessCodes() {
        assertThat(service.importDocument(input("BAD", "CANCEL", "# 标题")).error()).contains("knowledgeType");
        assertThat(service.importDocument(input("PROCESS", "CANCEL", "# 标题")).error()).contains("operationCode");
        assertThat(service.importDocument(input("OPERATION", "", "# 标题")).error()).contains("operationCode");
        assertThat(service.importDocument(new ProcessDocumentInput("OPERATION", "purchase", "CANCEL", "名称",
                List.of(), "描述", "# 标题")).error()).contains("processCode");
        assertThat(service.importDocument(new ProcessDocumentInput("OPERATION", "PURCHASE_ORDER", "CANCEL", " ",
                List.of(), "描述", "# 标题")).error()).contains("name");
        assertThat(service.importDocument(new ProcessDocumentInput("OPERATION", "PURCHASE_ORDER", "CANCEL", "名称",
                List.of("别名", "别名"), "描述", "# 标题")).error()).contains("重复");
        assertThat(service.importDocument(new ProcessDocumentInput("OPERATION", "PURCHASE_ORDER", "CANCEL", "名称",
                List.of(" "), "描述", "# 标题")).error()).contains("空白");
        assertThat(service.importDocument(new ProcessDocumentInput("OPERATION", "PURCHASE_ORDER", "CANCEL", "名称",
                List.of(), " ", "# 标题")).error()).contains("description");
        assertThat(service.importDocument(new ProcessDocumentInput("OPERATION", "PURCHASE_ORDER", "CANCEL", "名称",
                List.of(), "描述", "没有标题的正文")).error()).contains("Markdown");
        verify(mapper, never()).insertDocument(any());
    }

    @Test
    void importsCreatesUpdatesAndSkipsUnchangedDocument() {
        when(mapper.selectByBusinessKey("OPERATION", "PURCHASE_ORDER", "CANCEL")).thenReturn(null);
        when(mapper.insertDocument(any())).thenAnswer(invocation -> {
            AiProcessKnowledge document = invocation.getArgument(0);
            document.setId(3005L);
            return 1;
        });
        when(index.syncDocument(3005L, 1)).thenReturn(new ProcessSyncReport("sync", 3005L, "PURCHASE_ORDER",
                "CANCEL", 1, true, false, 1, 0, List.of(), null, 1, List.of()));
        var created = service.importDocument(input("OPERATION", "CANCEL", "# 取消采购订单\n\n正文"));
        assertThat(created.success()).isTrue();
        assertThat(created.id()).isEqualTo(3005L);
        assertThat(created.version()).isEqualTo(1);
        verify(index).syncDocument(3005L, 1);

        // 内容相同且同步成功：幂等跳过
        when(mapper.selectByBusinessKey("OPERATION", "PURCHASE_ORDER", "CANCEL"))
                .thenReturn(row(3005L, 1, 1, "SUCCESS", "# 取消采购订单\n\n正文"));
        var skipped = service.importDocument(input("OPERATION", "CANCEL", "# 取消采购订单\n\n正文"));
        assertThat(skipped.skipped()).isTrue();
        assertThat(skipped.success()).isTrue();

        // 修改正文：版本递增并同步新版本
        when(mapper.selectByBusinessKey("OPERATION", "PURCHASE_ORDER", "CANCEL"))
                .thenReturn(row(3005L, 1, 1, "SUCCESS", "# 旧正文"));
        when(mapper.updateContentAndBumpVersion(eq(3005L), any(), any(), any(), any(), eq(1), eq(1)))
                .thenReturn(1);
        when(index.syncDocument(3005L, 2)).thenReturn(new ProcessSyncReport("sync", 3005L, "PURCHASE_ORDER",
                "CANCEL", 2, true, false, 1, 0, List.of(), null, 1, List.of()));
        var updated = service.importDocument(input("OPERATION", "CANCEL", "# 取消采购订单\n\n新正文"));
        assertThat(updated.success()).isTrue();
        assertThat(updated.version()).isEqualTo(2);
        verify(index).syncDocument(3005L, 2);

        // 旧版本竞争失败不宣告成功
        when(mapper.updateContentAndBumpVersion(eq(3005L), any(), any(), any(), any(), eq(1), eq(1)))
                .thenReturn(0);
        var conflict = service.importDocument(input("OPERATION", "CANCEL", "# 取消采购订单\n\n新正文"));
        assertThat(conflict.success()).isFalse();
        assertThat(conflict.error()).contains("版本冲突");
    }

    @Test
    void setEnabledDeleteAndRetryUseLatestVersionAndDelegateReconcile() {
        when(mapper.selectAnyById(3005L)).thenReturn(row(3005L, 2, 1, "SUCCESS", "# 内容"));
        when(mapper.updateStatusAndBumpVersion(3005L, 0, 2)).thenReturn(1);
        when(index.syncDocument(3005L, 3)).thenReturn(new ProcessSyncReport("sync", 3005L, "PURCHASE_ORDER",
                "CANCEL", 3, true, false, 0, 1, List.of(), null, 1, List.of()));
        var disabled = service.deleteDocument(3005L);
        assertThat(disabled.success()).isTrue();
        assertThat(disabled.version()).isEqualTo(3);
        verify(index).syncDocument(3005L, 3);

        // 已经停用且同步成功：跳过
        when(mapper.selectAnyById(3005L)).thenReturn(row(3005L, 3, 0, "SUCCESS", "# 内容"));
        assertThat(service.setEnabled(3005L, false).skipped()).isTrue();

        // 重试按最新版本同步，旧候选版本不覆盖新版本
        AiProcessKnowledge stale = row(3005L, 1, 1, "FAILED", "# 内容");
        when(mapper.selectRetryCandidates(any(LocalDateTime.class), eq(10))).thenReturn(List.of(stale));
        when(mapper.selectAnyById(3005L)).thenReturn(row(3005L, 5, 1, "FAILED", "# 内容"));
        when(index.syncDocument(3005L, 5)).thenReturn(new ProcessSyncReport("sync", 3005L, "PURCHASE_ORDER",
                "CANCEL", 5, true, false, 1, 0, List.of(), null, 1, List.of()));
        var reports = service.retryFailed(10);
        assertThat(reports).hasSize(1);
        verify(index).syncDocument(3005L, 5);

        var reconcile = List.of(new ProcessReconcileReport(1L, 1, "SUCCESS", true, List.of(), List.of(),
                List.of()));
        when(index.reconcileAll()).thenReturn(reconcile);
        assertThat(service.reconcileReadOnly()).isEqualTo(reconcile);
        when(index.initializeAlias()).thenReturn(ProcessSyncReport.skipped("initialize", null, null, null, null, 0));
        assertThat(service.initializeIndex().success()).isTrue();
        when(index.rebuildAll()).thenReturn(ProcessSyncReport.skipped("rebuild", null, null, null, null, 0));
        assertThat(service.rebuildIndex().success()).isTrue();
        verify(index, never()).syncDocument(anyLong(), eq(1));
    }
}
