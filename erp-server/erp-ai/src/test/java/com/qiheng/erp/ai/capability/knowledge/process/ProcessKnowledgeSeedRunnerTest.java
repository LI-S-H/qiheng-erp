package com.qiheng.erp.ai.capability.knowledge.process;

import com.qiheng.erp.ai.capability.knowledge.process.index.ProcessSyncReport;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessImportResult;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProcessKnowledgeSeedRunnerTest {

    @TempDir
    Path temp;

    private static String doc(String name) {
        return "---\nknowledgeType: PROCESS\nprocessCode: PURCHASE_ORDER\noperationCode: \"\"\nname: \""
                + name + "\"\naliases: []\ndescription: \"流程描述\"\n---\n\n# " + name + "\n\n正文\n";
    }

    @Test
    void loaderRejectsDuplicateUnknownAndMissingFrontMatterFields() throws Exception {
        Path duplicate = temp.resolve("01-dup.md");
        Files.writeString(duplicate, doc("重复字段").replace("name: \"重复字段\"",
                "name: \"重复字段\"\nname: \"第二名称\""), StandardCharsets.UTF_8);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ProcessDocumentMarkdownLoader.load(temp))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("重复");

        Files.delete(duplicate);
        Path unknown = temp.resolve("02-unknown.md");
        Files.writeString(unknown, doc("未知字段").replace("description:", "extra: 1\ndescription:"),
                StandardCharsets.UTF_8);
        org.assertj.core.api.Assertions.assertThatThrownBy(() -> ProcessDocumentMarkdownLoader.load(temp))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("未知 front matter 字段");

        Files.delete(unknown);
        Files.writeString(temp.resolve("03-normal.md"), doc("正常流程"), StandardCharsets.UTF_8);
        assertThat(ProcessDocumentMarkdownLoader.load(temp)).hasSize(1);
    }

    @Test
    void seedAggregatesSuccessSkipFailureAndRejectsMissingDirectory() throws Exception {
        Files.writeString(temp.resolve("01-a.md"), doc("流程一"), StandardCharsets.UTF_8);
        Files.writeString(temp.resolve("02-b.md"), doc("流程二"), StandardCharsets.UTF_8);
        Files.writeString(temp.resolve("03-c.md"), doc("流程三"), StandardCharsets.UTF_8);
        ProcessDocumentService service = mock(ProcessDocumentService.class);
        when(service.importDocument(any())).thenReturn(
                new ProcessImportResult(1L, "PROCESS", "PURCHASE_ORDER", "", 1, false, true, null,
                        new ProcessSyncReport("import", 1L, "PURCHASE_ORDER", "", 1, true, false, 1, 0, java.util.List.of(),
                                null, 1, java.util.List.of())),
                new ProcessImportResult(2L, "PROCESS", "PURCHASE_ORDER", "", 1, true, true, null,
                        new ProcessSyncReport("import", 2L, "PURCHASE_ORDER", "", 1, true, true, 0, 0, java.util.List.of(),
                                null, 1, java.util.List.of())),
                new ProcessImportResult(null, "PROCESS", "PURCHASE_ORDER", "", null, false, false, "bad doc", null));
        var summary = new ProcessKnowledgeSeedRunner(service, temp).seed();
        assertThat(summary.total()).isEqualTo(3);
        assertThat(summary.imported()).isEqualTo(1);
        assertThat(summary.skipped()).isEqualTo(1);
        assertThat(summary.failures()).singleElement().asString().contains("03-c.md", "bad doc");
        assertThat(summary.success()).isFalse();

        var missing = new ProcessKnowledgeSeedRunner(service, temp.resolve("absent")).seed();
        assertThat(missing.failures()).isNotEmpty();
        assertThat(missing.imported()).isZero();
    }
}
