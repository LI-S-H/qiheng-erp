package com.qiheng.erp.search.domain;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Stream;

import static org.assertj.core.api.Assertions.assertThat;

/** 只读重解析首批 Markdown 正文，输出结构统计供阶段证据使用。 */
class DomainCorpusParseProbeTest {

    @Test
    void parseFirstBatchCorpusWithoutWritingDatabaseOrIndex() throws IOException {
        Path repoRoot = locateRepoRoot();
        Path dir = repoRoot == null ? Path.of("missing") : repoRoot.resolve("docs/knowledge/domain");
        if (!Files.isDirectory(dir)) {
            return;
        }
        MarkdownStructureParser parser = new MarkdownStructureParser();
        HierarchicalChunker chunker = new HierarchicalChunker();
        ChunkingOptions options = ChunkingOptions.defaults();
        List<Path> files;
        try (Stream<Path> stream = Files.list(dir)) {
            files = stream.filter(path -> path.getFileName().toString().endsWith(".md"))
                    .sorted(Comparator.comparing(path -> path.getFileName().toString())).toList();
        }
        if (files.isEmpty()) {
            return;
        }
        StringBuilder report = new StringBuilder();
        for (Path file : files) {
            String content = Files.readString(file, StandardCharsets.UTF_8);
            DocumentSection root = parser.parse(content);
            List<KnowledgeChunk> chunks = chunker.chunk(root, options, value -> {
                int cjk = 0;
                int other = 0;
                for (int index = 0; index < value.length(); index++) {
                    char c = value.charAt(index);
                    if (c >= 0x2E80 && c <= 0x9FFF || c >= 0xF900 && c <= 0xFAFF
                            || c >= 0xFF00 && c <= 0xFFEF) {
                        cjk++;
                    } else {
                        other++;
                    }
                }
                return Math.max(1, cjk + (other + 3) / 4);
            });
            long parents = chunks.stream().filter(KnowledgeChunk::parent).count();
            long searchable = chunks.stream().filter(KnowledgeChunk::searchable).count();
            long maxChild = chunks.stream().filter(KnowledgeChunk::searchable)
                    .mapToInt(KnowledgeChunk::tokenCount).max().orElse(0);
            long maxParent = chunks.stream().filter(KnowledgeChunk::parent)
                    .mapToInt(KnowledgeChunk::tokenCount).max().orElse(0);
            report.append(file.getFileName()).append(" headings=").append(countHeadings(root))
                    .append(" chunks=").append(chunks.size()).append(" parents=").append(parents)
                    .append(" searchable=").append(searchable).append(" maxChild=").append(maxChild)
                    .append(" maxParent=").append(maxParent).append('\n');
            assertThat(chunks).allMatch(chunk -> chunk.tokenCount() <= (chunk.parent()
                    ? options.parentMaxTokens() : options.childMaxTokens()));
        }
        Path evidenceRoot = repoRoot == null ? null : repoRoot.resolve(
                "docs/testing/evidence/2026-12-29-domain-rag-v1");
        if (evidenceRoot != null && Files.isDirectory(evidenceRoot)) {
            Files.writeString(evidenceRoot.resolve("p1-corpus-parse.txt"), report.toString(),
                    StandardCharsets.UTF_8);
        }
    }

    private Path locateRepoRoot() {
        Path current = Path.of("").toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++) {
            if (Files.isDirectory(current.resolve("docs/knowledge/domain"))) {
                return current;
            }
            current = current.getParent();
        }
        return null;
    }

    private long countHeadings(DocumentSection section) {
        long count = section.title().isBlank() ? 0 : 1;
        for (DocumentSection child : section.children()) {
            count += countHeadings(child);
        }
        return count;
    }
}
