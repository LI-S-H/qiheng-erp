package com.qiheng.erp.ai.capability.knowledge.process;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessDocumentInput;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;

/**
 * 受控流程知识文档加载器：解析 docs/knowledge/process 下 Markdown 的简单 front matter，
 * 拒绝未知字段、重复字段与未闭合头信息；供管理入口与测试复用。
 */
public final class ProcessDocumentMarkdownLoader {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private ProcessDocumentMarkdownLoader() {
    }

    public record Document(Path file, String knowledgeType, String processCode, String operationCode, String name,
                           List<String> aliases, String description, String content) {
        public ProcessDocumentInput toInput() {
            return new ProcessDocumentInput(knowledgeType, processCode, operationCode, name, aliases, description,
                    content);
        }
    }

    public static List<Document> load(Path directory) throws IOException {
        if (directory == null || !Files.isDirectory(directory)) {
            throw new IllegalArgumentException("流程知识文档目录不存在：" + directory);
        }
        List<Document> documents = new ArrayList<>();
        try (Stream<Path> stream = Files.list(directory)) {
            List<Path> files = stream.filter(Files::isRegularFile)
                    .filter(path -> path.getFileName().toString().matches("\\d+.*\\.md"))
                    .sorted()
                    .toList();
            for (Path file : files) {
                documents.add(parse(file));
            }
        }
        return List.copyOf(documents);
    }

    private static Document parse(Path file) throws IOException {
        List<String> lines = Files.readAllLines(file, StandardCharsets.UTF_8);
        if (lines.isEmpty() || !"---".equals(lines.getFirst().trim())) {
            throw new IllegalArgumentException("缺少 front matter: " + file);
        }
        int end = -1;
        for (int index = 1; index < lines.size(); index++) {
            if ("---".equals(lines.get(index).trim())) {
                end = index;
                break;
            }
        }
        if (end < 0) {
            throw new IllegalArgumentException("front matter 未闭合: " + file);
        }
        String type = null;
        String processCode = null;
        String operationCode = "";
        String name = null;
        String description = null;
        List<String> aliases = new ArrayList<>();
        boolean inAliases = false;
        Set<String> seenKeys = new HashSet<>();
        for (int index = 1; index < end; index++) {
            String line = lines.get(index);
            if (line.startsWith("  - ")) {
                if (!inAliases) {
                    throw new IllegalArgumentException("非 aliases 列表行: " + file + ":" + (index + 1));
                }
                aliases.add(decode(line.substring(4).trim(), file));
                continue;
            }
            inAliases = false;
            int colon = line.indexOf(':');
            if (colon <= 0) {
                throw new IllegalArgumentException("无法解析 front matter 行: " + file + ":" + (index + 1));
            }
            String key = line.substring(0, colon).trim();
            if (!seenKeys.add(key)) {
                throw new IllegalArgumentException("front matter 字段重复 " + key + ": " + file);
            }
            String value = line.substring(colon + 1).trim();
            switch (key) {
                case "knowledgeType" -> type = decode(value, file);
                case "processCode" -> processCode = decode(value, file);
                case "operationCode" -> operationCode = decode(value, file);
                case "name" -> name = decode(value, file);
                case "aliases" -> {
                    inAliases = true;
                    if (!value.isEmpty() && !value.equals("[]")) {
                        throw new IllegalArgumentException("aliases 只支持块列表或 []: " + file);
                    }
                }
                case "description" -> description = decode(value, file);
                default -> throw new IllegalArgumentException("未知 front matter 字段 " + key + ": " + file);
            }
        }
        String content = String.join("\n", lines.subList(end + 1, lines.size())).strip() + "\n";
        return new Document(file, type, processCode, operationCode, name, List.copyOf(aliases), description, content);
    }

    private static String decode(String value, Path file) {
        String text = value.trim();
        if (text.startsWith("\"") && text.endsWith("\"")) {
            try {
                return MAPPER.readValue(text, String.class);
            } catch (Exception error) {
                throw new IllegalArgumentException("front matter 引号字符串非法: " + file + " -> " + text);
            }
        }
        return text;
    }
}
