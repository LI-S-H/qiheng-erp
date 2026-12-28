package com.qiheng.erp.search.domain;

import org.commonmark.ext.gfm.tables.TablesExtension;
import org.commonmark.node.Code;
import org.commonmark.node.Heading;
import org.commonmark.node.Node;
import org.commonmark.node.SourceSpan;
import org.commonmark.node.SoftLineBreak;
import org.commonmark.node.HardLineBreak;
import org.commonmark.node.Text;
import org.commonmark.parser.IncludeSourceSpans;
import org.commonmark.parser.Parser;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Deque;
import java.util.List;

/**
 * 使用 CommonMark AST 和源码位置构建 Markdown 章节树。
 *
 * <p>代码块中的井号不会被识别为标题，表格由 GFM Tables 扩展解析；同名标题和跳级标题按出现顺序
 * 入栈、出栈。解析前统一去除 BOM 并把 CRLF/CR 规范化为 LF，保留其余源文本。</p>
 */
public final class MarkdownStructureParser {

    private final Parser parser = Parser.builder()
            .extensions(List.of(TablesExtension.create()))
            .includeSourceSpans(IncludeSourceSpans.BLOCKS)
            .build();

    /**
     * 规范化 Markdown 文本：去 BOM，CRLF/CR 统一为 LF。
     *
     * @param source 原始文本
     * @return 规范化文本，null 视为空串
     */
    public static String normalize(String source) {
        if (source == null) {
            return "";
        }
        String value = source;
        if (!value.isEmpty() && value.charAt(0) == '\uFEFF') {
            value = value.substring(1);
        }
        return value.replace("\r\n", "\n").replace('\r', '\n');
    }

    /**
     * 解析 Markdown 为章节树。
     *
     * @param source 原始 Markdown
     * @return 根节点，level=0、title 为空；直属正文为第一个标题前的正文
     */
    public DocumentSection parse(String source) {
        String normalized = normalize(source);
        List<String> lines = splitLines(normalized);
        Node document = parser.parse(normalized);
        List<HeadingOccurrence> headings = new ArrayList<>();
        collectHeadings(document, lines, headings);
        headings.sort(Comparator.comparingInt(HeadingOccurrence::startLine)
                .thenComparingInt(item -> item.level()));

        int firstHeadingLine = headings.isEmpty() ? lines.size() : headings.get(0).startLine();
        String rootDirect = slice(lines, 0, firstHeadingLine).strip();
        DocumentSection root = new DocumentSection("", 0, "", rootDirect,
                rootDirect.isEmpty() ? "" : rootDirect, 0);

        Deque<DocumentSection> stack = new ArrayDeque<>();
        Deque<Integer> levels = new ArrayDeque<>();
        Deque<List<String>> paths = new ArrayDeque<>();
        for (int index = 0; index < headings.size(); index++) {
            HeadingOccurrence occurrence = headings.get(index);
            int sectionEnd = findSectionEnd(headings, index, lines.size());
            int nextAnyHeading = index + 1 < headings.size() ? headings.get(index + 1).startLine() : lines.size();
            String direct = slice(lines, occurrence.contentStartLine(), nextAnyHeading).strip();
            String subtree = slice(lines, occurrence.contentStartLine(), sectionEnd).strip();

            while (!levels.isEmpty() && levels.peekLast() >= occurrence.level()) {
                levels.removeLast();
                stack.removeLast();
                paths.removeLast();
            }
            List<String> parentPath = paths.isEmpty() ? List.of() : paths.peekLast();
            List<String> currentPath = new ArrayList<>(parentPath);
            currentPath.add(occurrence.title());
            String path = String.join(" > ", currentPath);
            DocumentSection section = new DocumentSection(occurrence.title(), occurrence.level(), path,
                    direct, subtree, index + 1);

            while (!stack.isEmpty() && stack.peekLast().level() >= occurrence.level()) {
                stack.removeLast();
            }
            if (stack.isEmpty()) {
                root.addChild(section);
            } else {
                stack.peekLast().addChild(section);
            }
            stack.addLast(section);
            levels.addLast(occurrence.level());
            paths.addLast(List.copyOf(currentPath));
        }
        return root;
    }

    private void collectHeadings(Node node, List<String> lines, List<HeadingOccurrence> result) {
        if (node instanceof Heading heading) {
            int startLine = firstLine(heading);
            int contentStart = headingContentStartLine(heading, startLine, lines);
            result.add(new HeadingOccurrence(heading.getLevel(), headingText(heading), startLine, contentStart));
        }
        Node child = node.getFirstChild();
        while (child != null) {
            collectHeadings(child, lines, result);
            child = child.getNext();
        }
    }

    private static int firstLine(Node node) {
        List<SourceSpan> spans = node.getSourceSpans();
        if (spans == null || spans.isEmpty()) {
            return 0;
        }
        return spans.stream().mapToInt(SourceSpan::getLineIndex).min().orElse(0);
    }

    /**
     * 标题正文从标题下一行开始；Setext 标题还要跳过下划线行。
     * CommonMark 标题节点无法直接给出标题块末行，这里按下一行是否为 Setext 下划线判断。
     */
    private static int headingContentStartLine(Heading heading, int startLine, List<String> lines) {
        if ((heading.getLevel() == 1 || heading.getLevel() == 2) && startLine + 1 < lines.size()) {
            String headingLine = lines.get(startLine).stripLeading();
            // ATX 标题自身以 # 开头时，下一行 --- 是正文/分隔线，不是 Setext 下划线。
            if (!headingLine.startsWith("#")) {
                String next = lines.get(startLine + 1);
                if (next.matches("^ {0,3}(=+|-+)\\s*$")) {
                    return startLine + 2;
                }
            }
        }
        return startLine + 1;
    }

    private static String headingText(Heading heading) {
        StringBuilder text = new StringBuilder();
        appendInlineText(heading, text);
        return text.toString().strip();
    }

    private static void appendInlineText(Node node, StringBuilder text) {
        Node child = node.getFirstChild();
        while (child != null) {
            if (child instanceof Text value) {
                text.append(value.getLiteral());
            } else if (child instanceof Code code) {
                text.append(code.getLiteral());
            } else if (child instanceof SoftLineBreak || child instanceof HardLineBreak) {
                text.append(' ');
            } else if (!(child instanceof Heading)) {
                appendInlineText(child, text);
            }
            child = child.getNext();
        }
    }

    private static int findSectionEnd(List<HeadingOccurrence> headings, int index, int lineCount) {
        int level = headings.get(index).level();
        for (int next = index + 1; next < headings.size(); next++) {
            if (headings.get(next).level() <= level) {
                return headings.get(next).startLine();
            }
        }
        return lineCount;
    }

    private static List<String> splitLines(String text) {
        List<String> lines = new ArrayList<>();
        int start = 0;
        for (int index = 0; index < text.length(); index++) {
            if (text.charAt(index) == '\n') {
                lines.add(text.substring(start, index));
                start = index + 1;
            }
        }
        if (start <= text.length()) {
            lines.add(text.substring(start));
        }
        return lines;
    }

    private static String slice(List<String> lines, int fromLine, int toLine) {
        int from = Math.max(0, Math.min(fromLine, lines.size()));
        int to = Math.max(from, Math.min(toLine, lines.size()));
        if (from >= to) {
            return "";
        }
        return String.join("\n", lines.subList(from, to));
    }

    private record HeadingOccurrence(int level, String title, int startLine, int contentStartLine) {
    }
}
