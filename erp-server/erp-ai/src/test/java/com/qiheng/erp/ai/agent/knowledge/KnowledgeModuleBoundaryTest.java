package com.qiheng.erp.ai.agent.knowledge;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/** P1 目录职责边界检查：知识业务层不得反向依赖智能体运行时、工具或消息对象。 */
class KnowledgeModuleBoundaryTest {

    private static final Path MAIN = Path.of("src/main/java/com/qiheng/erp/ai");
    private static final List<String> BUSINESS_FILES = List.of(
            "capability/knowledge/metric/MetricKnowledgeService.java",
            "capability/knowledge/metric/MetricIndexService.java",
            "capability/knowledge/domain/DomainKnowledgeService.java",
            "capability/knowledge/domain/DomainIndexService.java",
            "capability/knowledge/domain/DomainDocumentService.java",
            "capability/knowledge/domain/DomainQueryRewriter.java",
            "capability/knowledge/domain/DomainRetrievalService.java");

    @Test
    void knowledgeBusinessServicesDoNotDependOnAgentRuntimeOrMessages() throws IOException {
        for (String relative : BUSINESS_FILES) {
            String source = Files.readString(MAIN.resolve(relative), StandardCharsets.UTF_8);
            assertThat(source).as(relative)
                    .doesNotContain("com.qiheng.erp.ai.agent.")
                    .doesNotContain("org.springframework.ai.chat.messages")
                    .doesNotContain("ToolContext")
                    .doesNotContain("OverAllState")
                    .doesNotContain("ToolResponseMessage")
                    .doesNotContain("Checkpoint");
        }
        // 所有知识业务能力（含流程层）都不得反向依赖智能体接入层或运行时对象。
        Path capabilityRoot = MAIN.resolve("capability/knowledge");
        try (var stream = Files.walk(capabilityRoot)) {
            List<Path> files = stream.filter(path -> path.toString().endsWith(".java")).toList();
            assertThat(files).isNotEmpty();
            for (Path file : files) {
                String source = Files.readString(file, StandardCharsets.UTF_8);
                assertThat(source).as(file.toString())
                        .doesNotContain("com.qiheng.erp.ai.agent.")
                        .doesNotContain("org.springframework.ai.chat.messages")
                        .doesNotMatch("(?s).*\\bimport\\s+[^;]*(ToolContext|OverAllState|ToolResponseMessage|Checkpoint)\\b.*")
                        .doesNotMatch("(?s).*\\b(ToolContext|OverAllState|ToolResponseMessage|Checkpoint)\\s+[a-zA-Z_].*");
            }
        }
    }

    @Test
    void searchPublicModuleKeepsNoBusinessOrAgentStateConcepts() throws IOException {
        Path searchRoot = Path.of("../erp-search/src/main/java/com/qiheng/erp/search");
        try (var stream = Files.walk(searchRoot)) {
            List<Path> files = stream.filter(path -> path.toString().endsWith(".java")).toList();
            assertThat(files).isNotEmpty();
            for (Path file : files) {
                String source = Files.readString(file, StandardCharsets.UTF_8);
                assertThat(source).as(file.toString())
                        .doesNotContain("com.qiheng.erp.ai.")
                        .doesNotContain("OverAllState")
                        .doesNotContain("ToolResponseMessage")
                        .doesNotContain("PURCHASE_ORDER")
                        .doesNotContain("SALES_ORDER");
            }
        }
    }
}
