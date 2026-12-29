package com.qiheng.erp.ai.capability.knowledge.process;

import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessDocumentInput;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/** 测试辅助：复用生产受控加载器读取 docs/knowledge/process 文档。 */
final class ProcessKnowledgeDocLoader {

    private ProcessKnowledgeDocLoader() {
    }

    record Document(Path file, String knowledgeType, String processCode, String operationCode, String name,
                    List<String> aliases, String description, String content) {
        ProcessDocumentInput toInput() {
            return new ProcessDocumentInput(knowledgeType, processCode, operationCode, name, aliases, description,
                    content);
        }
    }

    static List<Document> load(Path directory) throws IOException {
        return ProcessDocumentMarkdownLoader.load(directory).stream()
                .map(doc -> new Document(doc.file(), doc.knowledgeType(), doc.processCode(), doc.operationCode(),
                        doc.name(), doc.aliases(), doc.description(), doc.content()))
                .toList();
    }
}
