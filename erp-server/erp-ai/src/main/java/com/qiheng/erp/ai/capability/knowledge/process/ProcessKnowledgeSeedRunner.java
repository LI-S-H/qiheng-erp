package com.qiheng.erp.ai.capability.knowledge.process;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * 受控流程知识种子导入入口：仅在显式开启 erp.ai.process-knowledge.seed.enabled=true 时启动执行，
 * 通过 ProcessDocumentService 幂等导入 docs/knowledge/process 下全部文档；默认关闭，不覆盖无关数据。
 */
public final class ProcessKnowledgeSeedRunner implements ApplicationRunner {

    private static final Logger log = LoggerFactory.getLogger(ProcessKnowledgeSeedRunner.class);

    public record Summary(int total, int imported, int skipped, List<String> failures) {
        public boolean success() {
            return failures.isEmpty();
        }
    }

    private final ProcessDocumentService documentService;
    private final Path directory;

    public ProcessKnowledgeSeedRunner(ProcessDocumentService documentService, Path directory) {
        this.documentService = documentService;
        this.directory = directory;
    }

    @Override
    public void run(ApplicationArguments args) {
        try {
            Summary summary = seed();
            if (summary.success()) {
                log.info("流程知识种子导入完成 total={} imported={} skipped={}", summary.total(), summary.imported(),
                        summary.skipped());
            } else {
                log.error("流程知识种子导入存在失败 total={} imported={} skipped={} failures={}", summary.total(),
                        summary.imported(), summary.skipped(), summary.failures());
            }
        } catch (RuntimeException error) {
            log.error("流程知识种子导入异常 directory={} errorType={}", directory, error.getClass().getSimpleName(),
                    error);
        }
    }

    public Summary seed() {
        try {
            List<ProcessDocumentMarkdownLoader.Document> documents = ProcessDocumentMarkdownLoader.load(directory);
            int imported = 0;
            int skipped = 0;
            List<String> failures = new ArrayList<>();
            for (var document : documents) {
                var result = documentService.importDocument(document.toInput());
                if (!result.success()) {
                    failures.add(document.file().getFileName() + ": " + result.error());
                } else if (result.skipped()) {
                    skipped++;
                } else {
                    imported++;
                }
            }
            return new Summary(documents.size(), imported, skipped, List.copyOf(failures));
        } catch (Exception error) {
            return new Summary(0, 0, 0, List.of(error.getClass().getSimpleName() + ": "
                    + (error.getMessage() == null ? "" : error.getMessage())));
        }
    }
}
