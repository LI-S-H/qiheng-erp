package com.qiheng.erp.search.domain;

import java.util.ArrayList;
import java.util.List;
import java.util.function.ToIntFunction;

/**
 * 领域知识结构切片器。
 *
 * <p>按章节树选择互不嵌套的父块，并生成独立块或检索子块。块只保存对应源文本并去掉首尾空白，
 * 不拼接标题、路径、摘要或关键词。临时块键和顺序由本类分配，不分配数据库 ID。</p>
 */
public final class HierarchicalChunker {

    private final SemanticChunker semanticChunker = new SemanticChunker();

    /**
     * 切分文档章节树。
     *
     * @param root         文档根章节
     * @param options      切片配置
     * @param tokenCounter token 估算函数
     * @return 先序排列、父块在子块之前的临时知识块
     */
    public List<KnowledgeChunk> chunk(DocumentSection root, ChunkingOptions options,
                                      ToIntFunction<String> tokenCounter) {
        return chunk(root, options, tokenCounter, null);
    }

    /**
     * 切分文档章节树，允许为超长连续正文注入语义边界向量能力。
     *
     * @param embedder 可选批量向量能力，只用于评估长连续正文边界
     */
    public List<KnowledgeChunk> chunk(DocumentSection root, ChunkingOptions options,
                                      ToIntFunction<String> tokenCounter, SemanticChunker.Embedder embedder) {
        if (root == null) {
            throw new IllegalArgumentException("文档章节根节点不能为空");
        }
        if (options == null || tokenCounter == null) {
            throw new IllegalArgumentException("切片配置和 token 估算函数不能为空");
        }
        Session session = new Session(options, tokenCounter, embedder);
        return session.run(root);
    }

    private final class Session {
        private final ChunkingOptions options;
        private final ToIntFunction<String> counter;
        private final SemanticChunker.Embedder embedder;
        private final List<KnowledgeChunk> result = new ArrayList<>();
        private int sequence = 0;

        private Session(ChunkingOptions options, ToIntFunction<String> counter, SemanticChunker.Embedder embedder) {
            this.options = options;
            this.counter = counter;
            this.embedder = embedder;
        }

        private List<KnowledgeChunk> run(DocumentSection root) {
            String documentTitle = root.children().stream()
                    .filter(section -> section.level() == 1 && !section.title().isBlank())
                    .map(DocumentSection::title).findFirst().orElse("文档正文");
            String rootDirect = root.directContent().strip();
            if (!rootDirect.isEmpty()) {
                emitStandaloneContent(documentTitle, documentTitle, rootDirect);
            }
            for (DocumentSection section : root.children()) {
                if (section.level() == 1) {
                    handleDocumentTitle(section);
                } else {
                    emitTopic(section);
                }
            }
            return List.copyOf(result);
        }

        /** H1 是文档标题，不默认包整篇；只处理直属正文并继续处理其下主题。 */
        private void handleDocumentTitle(DocumentSection section) {
            String direct = section.directContent().strip();
            if (!direct.isEmpty()) {
                emitStandaloneContent(section.title(), section.path(), direct);
            }
            for (DocumentSection child : section.children()) {
                emitTopic(child);
            }
        }

        private void emitTopic(DocumentSection section) {
            String subtree = section.subtreeContent().strip();
            String direct = section.directContent().strip();
            if (subtree.isEmpty() && !section.hasChildren()) {
                return;
            }
            int subtreeTokens = subtree.isEmpty() ? 0 : counter.applyAsInt(subtree);
            if (!section.hasChildren()) {
                if (direct.isEmpty()) {
                    return;
                }
                int tokens = counter.applyAsInt(direct);
                if (tokens <= options.childMaxTokens() && tokens <= options.shortBlockTokens()) {
                    addChunk(null, section.title(), section.path(), direct, true);
                } else if (tokens <= options.parentMaxTokens()) {
                    emitParentWithChildren(section.title(), section.path(), direct);
                } else {
                    emitLongContent(section.title(), section.path(), direct);
                }
                return;
            }
            if (subtreeTokens > 0 && subtreeTokens <= options.parentMaxTokens() && !direct.isEmpty()) {
                String parentKey = addChunk(null, section.title(), section.path(), subtree, false).clientKey();
                emitChildContents(parentKey, section.title(), section.path(), direct);
                for (DocumentSection child : section.children()) {
                    emitDescendantDirect(parentKey, child);
                }
                return;
            }
            if (!direct.isEmpty()) {
                emitStandaloneContent(section.title(), section.path(), direct);
            }
            for (DocumentSection child : section.children()) {
                emitTopic(child);
            }
        }

        private void emitDescendantDirect(String parentKey, DocumentSection section) {
            String direct = section.directContent().strip();
            if (!direct.isEmpty()) {
                emitChildContents(parentKey, section.title(), section.path(), direct);
            }
            for (DocumentSection child : section.children()) {
                emitDescendantDirect(parentKey, child);
            }
        }

        private void emitStandaloneContent(String title, String path, String content) {
            int tokens = counter.applyAsInt(content);
            if (tokens <= options.childMaxTokens()) {
                addChunk(null, title, path, content, true);
                return;
            }
            if (tokens <= options.parentMaxTokens()) {
                emitParentWithChildren(title, path, content);
                return;
            }
            emitLongContent(title, path, content);
        }

        private void emitParentWithChildren(String title, String path, String content) {
            String normalized = content.strip();
            List<String> children = splitContent(normalized, options.childMaxTokens());
            if (children.size() == 1 && children.getFirst().equals(normalized)) {
                addChunk(null, title, path, normalized, true);
                return;
            }
            KnowledgeChunk parent = addChunk(null, title, path, normalized, false);
            for (String child : children) {
                addChunk(parent.clientKey(), title, path, child, true);
            }
        }

        private void emitLongContent(String title, String path, String content) {
            List<String> logical = splitContent(content, options.parentMaxTokens());
            if (logical.isEmpty()) {
                return;
            }
            for (String piece : logical) {
                String stripped = piece.strip();
                if (stripped.isEmpty()) {
                    continue;
                }
                int tokens = counter.applyAsInt(stripped);
                if (tokens <= options.childMaxTokens()) {
                    addChunk(null, title, path, stripped, true);
                } else {
                    emitParentWithChildren(title, path, stripped);
                }
            }
        }

        private void emitChildContents(String parentKey, String title, String path, String content) {
            for (String child : splitContent(content, options.childMaxTokens())) {
                addChunk(parentKey, title, path, child, true);
            }
        }

        private List<String> splitContent(String content, int maxTokens) {
            String stripped = content.strip();
            if (counter.applyAsInt(stripped) <= maxTokens) {
                return List.of(stripped);
            }
            List<String> table = splitTable(stripped, maxTokens);
            if (table != null) {
                return table;
            }
            List<String> code = splitCodeBlock(stripped, maxTokens);
            if (code != null) {
                return code;
            }
            return semanticChunker.split(stripped, maxTokens, options.overlapMaxTokens(), options, counter, embedder);
        }

        /**
         * 长表按行分段，每段保留原表头和分隔行；行本身超限时交给后续兜底。
         */
        private List<String> splitTable(String content, int maxTokens) {
            String[] lines = content.split("\n", -1);
            int separator = -1;
            for (int index = 1; index < lines.length; index++) {
                if (lines[index].matches("^\\s*\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)+\\|?\\s*$")) {
                    separator = index;
                    break;
                }
            }
            if (separator < 1 || separator + 1 >= lines.length) {
                return null;
            }
            int tableStart = separator - 1;
            if (!lines[tableStart].contains("|")) {
                return null;
            }
            int tableEnd = separator + 1;
            while (tableEnd < lines.length && lines[tableEnd].contains("|")
                    && !lines[tableEnd].isBlank()) {
                tableEnd++;
            }
            String header = lines[tableStart] + "\n" + lines[separator];
            List<String> chunks = new ArrayList<>();
            String prefix = String.join("\n", java.util.Arrays.copyOfRange(lines, 0, tableStart)).strip();
            if (!prefix.isEmpty()) {
                chunks.addAll(splitContent(prefix, maxTokens));
            }
            StringBuilder current = new StringBuilder(header);
            for (int index = separator + 1; index < tableEnd; index++) {
                String row = lines[index];
                String candidate = current + "\n" + row;
                if (counter.applyAsInt(candidate) > maxTokens && current.length() > header.length()) {
                    chunks.add(current.toString().strip());
                    current = new StringBuilder(header);
                }
                current.append('\n').append(row);
            }
            if (current.length() > header.length()) {
                chunks.add(current.toString().strip());
            }
            String suffix = String.join("\n", java.util.Arrays.copyOfRange(lines, tableEnd, lines.length)).strip();
            if (!suffix.isEmpty()) {
                chunks.addAll(splitContent(suffix, maxTokens));
            }
            for (String chunk : chunks) {
                if (counter.applyAsInt(chunk) > maxTokens) {
                    return null;
                }
            }
            return chunks;
        }

        /** 长代码块以完整逻辑行为先，分段时补齐围栏，保证每块仍是合法 Markdown。 */
        private List<String> splitCodeBlock(String content, int maxTokens) {
            String[] lines = content.split("\n", -1);
            if (lines.length < 2 || !lines[0].stripLeading().startsWith("```")) {
                return null;
            }
            String opening = lines[0].stripLeading();
            int markerLength = 0;
            while (markerLength < opening.length()
                    && (opening.charAt(markerLength) == '`' || opening.charAt(markerLength) == '~')) {
                markerLength++;
            }
            String fence = opening.substring(0, markerLength);
            int closing = -1;
            for (int index = lines.length - 1; index > 0; index--) {
                if (lines[index].strip().startsWith(fence)
                        && lines[index].strip().substring(markerLength).isBlank()) {
                    closing = index;
                    break;
                }
            }
            if (closing <= 0) {
                return null;
            }
            List<String> chunks = new ArrayList<>();
            StringBuilder current = new StringBuilder(opening);
            boolean hasLine = false;
            for (int index = 1; index < closing; index++) {
                String line = lines[index];
                String candidate = current + "\n" + line + "\n" + fence;
                if (counter.applyAsInt(candidate) > maxTokens && hasLine) {
                    current.append('\n').append(fence);
                    chunks.add(current.toString().strip());
                    current = new StringBuilder(opening);
                    hasLine = false;
                }
                current.append('\n').append(line);
                hasLine = true;
            }
            if (hasLine) {
                current.append('\n').append(fence);
                chunks.add(current.toString().strip());
            }
            if (chunks.size() < 2) {
                return null;
            }
            for (String chunk : chunks) {
                if (counter.applyAsInt(chunk) > maxTokens) {
                    return null;
                }
            }
            return chunks;
        }

        private KnowledgeChunk addChunk(String parentKey, String title, String path, String content,
                                        boolean searchable) {
            String normalized = content.strip();
            int tokens = counter.applyAsInt(normalized);
            int limit = searchable ? options.childMaxTokens() : options.parentMaxTokens();
            if (tokens > limit) {
                throw new IllegalStateException("生成的块超过 token 上限：tokens=" + tokens + " limit=" + limit);
            }
            String key = "k-" + (++sequence);
            KnowledgeChunk chunk = new KnowledgeChunk(key, parentKey, title, path, normalized, tokens,
                    searchable, sequence);
            result.add(chunk);
            return chunk;
        }
    }
}
