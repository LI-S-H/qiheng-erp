package com.qiheng.erp.ai.capability.knowledge.process;

import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;

/** P9 流程知识文档清单、结构、状态枚举一致性与 Mermaid 状态机语法校验。 */
class ProcessKnowledgeDocumentsTest {

    private static final Path DOCS = Path.of("..", "..", "docs", "knowledge", "process");
    private static final Pattern STATE_DECL = Pattern.compile("^state\\s+\"([^\"]+)\"\\s+as\\s+([A-Za-z][A-Za-z0-9_]*)$");
    private static final Pattern TRANSITION = Pattern.compile(
            "^(\\[\\*\\]|[A-Za-z][A-Za-z0-9_]*)\\s*-->\\s*(\\[\\*\\]|[A-Za-z][A-Za-z0-9_]*)(\\s*:\\s*.+)?$");

    private static Map<String, Set<String>> expectedProcessStates() throws Exception {
        Set<String> stockBill = enumNamesFromSource(Path.of("..", "erp-warehouse", "src", "main", "java",
                "com", "qiheng", "erp", "warehouse", "domain", "stockbill", "enums", "StockBillStatus.java"));
        Map<String, Set<String>> expected = new LinkedHashMap<>();
        expected.put("PURCHASE_ORDER", enumNamesFromSource(Path.of("..", "erp-purchase", "src", "main", "java",
                "com", "qiheng", "erp", "purchase", "domain", "purchaseorder", "enums", "PurchaseOrderStatus.java")));
        expected.put("SALES_ORDER", enumNamesFromSource(Path.of("..", "erp-sales", "src", "main", "java",
                "com", "qiheng", "erp", "sales", "domain", "salesorder", "enums", "SalesOrderStatus.java")));
        Set<String> returnStates = enumNamesFromSource(Path.of("..", "erp-return", "src", "main", "java",
                "com", "qiheng", "erp", "returnorder", "domain", "enums", "ReturnStatus.java"));
        expected.put("PURCHASE_RETURN", returnStates);
        expected.put("SALES_RETURN", returnStates);
        expected.put("INBOUND", stockBill);
        expected.put("OUTBOUND", stockBill);
        expected.put("STOCK_ADJUST", stockBill);
        return expected;
    }

    /** 直接读取真实枚举源码常量，避免测试硬编码与枚举漂移。 */
    private static Set<String> enumNamesFromSource(Path file) throws IOException {
        String source = java.nio.file.Files.readString(file).replaceAll("(?s)/\\*.*?\\*/", " ")
                .replaceAll("//[^\\r\\n]*", " ");
        int start = source.indexOf('{');
        int semicolon = source.indexOf(';', start);
        int close = source.lastIndexOf('}');
        int end = semicolon > start ? semicolon : close;
        String body = end > start ? source.substring(start + 1, end) : "";
        Set<String> names = new LinkedHashSet<>();
        for (String part : body.split(",")) {
            String cleaned = part.replaceAll("@[A-Za-z0-9_]+(\\([^)]*\\))?", "").trim();
            if (cleaned.matches("[A-Z][A-Z0-9_]*")) {
                names.add(cleaned);
            }
        }
        return names;
    }

    @Test
    void documentsCoverProcessesOperationsToolsAndContainRequiredSections() throws Exception {
        List<ProcessKnowledgeDocLoader.Document> docs = ProcessKnowledgeDocLoader.load(DOCS);
        assertThat(docs).hasSizeGreaterThanOrEqualTo(40);
        Map<String, ProcessKnowledgeDocLoader.Document> keys = new LinkedHashMap<>();
        for (var doc : docs) {
            assertThat(doc.knowledgeType()).as(doc.file().toString()).isIn("PROCESS", "OPERATION");
            assertThat(doc.processCode()).as(doc.file().toString()).isNotBlank();
            assertThat(doc.name()).as(doc.file().toString()).isNotBlank();
            assertThat(doc.description()).as(doc.file().toString()).isNotBlank()
                    .hasSizeLessThanOrEqualTo(200);
            assertThat(doc.content()).as(doc.file().toString()).startsWith("# ");
            String key = doc.knowledgeType() + "|" + doc.processCode() + "|" + doc.operationCode();
            assertThat(keys.putIfAbsent(key, doc)).as("重复业务键 " + key).isNull();
            if ("PROCESS".equals(doc.knowledgeType())) {
                assertThat(doc.operationCode()).as(doc.file().toString()).isEmpty();
                assertThat(doc.content()).contains("## 业务用途", "## 状态含义", "## 状态转换条件",
                        "## 操作产生的业务影响", "## 相关模块及单据", "## 异常情况和限制", "```mermaid");
                validateMermaid(doc);
            } else {
                assertThat(doc.operationCode()).as(doc.file().toString()).isNotBlank();
                assertThat(doc.content()).contains("## 操作目的", "## 允许状态", "## 操作前检查",
                        "## 操作影响", "## 执行限制");
            }
        }
        // 门禁绑定的写工具流程与操作都必须有权威文档
        for (String process : List.of("PURCHASE_ORDER", "SALES_ORDER", "PURCHASE_RETURN", "SALES_RETURN")) {
            assertThat(keys).containsKey("PROCESS|" + process + "|");
            for (String operation : List.of("CREATE", "UPDATE", "SUBMIT", "CANCEL")) {
                assertThat(keys).as(process + "/" + operation)
                        .containsKey("OPERATION|" + process + "|" + operation);
            }
        }
    }

    @Test
    void processStateMachinesMatchRealEnumsAndParseAsStateDiagrams() throws Exception {
        List<ProcessKnowledgeDocLoader.Document> docs = ProcessKnowledgeDocLoader.load(DOCS);
        Map<String, Set<String>> expectedStates = expectedProcessStates();
        for (var doc : docs) {
            if (!"PROCESS".equals(doc.knowledgeType())) {
                continue;
            }
            Set<String> states = declaredStates(doc);
            if (expectedStates.containsKey(doc.processCode())) {
                assertThat(states).as(doc.file().toString())
                        .containsExactlyInAnyOrderElementsOf(expectedStates.get(doc.processCode()));
            }
        }
        // 采购/销售订单不存在独立驳回状态，退货以取消表达整单不通过
        for (var doc : docs) {
            if ("PROCESS".equals(doc.knowledgeType())
                    && List.of("PURCHASE_ORDER", "SALES_ORDER").contains(doc.processCode())) {
                assertThat(doc.content()).doesNotContain("REJECTED", "驳回状态 as");
            }
        }
    }

    private void validateMermaid(ProcessKnowledgeDocLoader.Document doc) {
        String content = doc.content();
        int fences = 0;
        int index = 0;
        while (true) {
            int start = content.indexOf("```mermaid", index);
            if (start < 0) {
                break;
            }
            fences++;
            int bodyStart = content.indexOf('\n', start) + 1;
            int end = content.indexOf("```", bodyStart);
            assertThat(end).as("mermaid 代码块未闭合 " + doc.file()).isGreaterThan(bodyStart);
            String body = content.substring(bodyStart, end);
            validateStateDiagram(body, doc.file().toString());
            index = end + 3;
        }
        assertThat(fences).as(doc.file().toString()).isGreaterThanOrEqualTo(1);
        assertThat(content.chars().filter(ch -> ch == '`').count() % 6).as("代码围栏配对 " + doc.file()).isZero();
    }

    private Set<String> declaredStates(ProcessKnowledgeDocLoader.Document doc) {
        String content = doc.content();
        int start = content.indexOf("```mermaid");
        int bodyStart = content.indexOf('\n', start) + 1;
        String body = content.substring(bodyStart, content.indexOf("```", bodyStart));
        Set<String> states = new LinkedHashSet<>();
        for (String raw : body.split("\\R")) {
            String line = raw.strip();
            Matcher matcher = STATE_DECL.matcher(line);
            if (matcher.matches()) {
                states.add(matcher.group(2));
            }
        }
        return states;
    }

    private void validateStateDiagram(String body, String file) {
        List<String> lines = body.lines().map(String::strip).filter(line -> !line.isEmpty()).toList();
        assertThat(lines).as(file).isNotEmpty();
        assertThat(lines.getFirst()).as(file).isEqualTo("stateDiagram-v2");
        Set<String> states = new LinkedHashSet<>();
        List<String[]> transitions = new java.util.ArrayList<>();
        for (String line : lines.subList(1, lines.size())) {
            if (line.startsWith("direction ")) {
                assertThat(line).as(file).matches("direction (TB|LR|RL|BT)");
                continue;
            }
            Matcher decl = STATE_DECL.matcher(line);
            if (decl.matches()) {
                assertThat(states.add(decl.group(2))).as("重复状态 " + decl.group(2) + " " + file).isTrue();
                continue;
            }
            Matcher transition = TRANSITION.matcher(line);
            assertThat(transition.matches()).as("无法解析 Mermaid 行 " + file + ": " + line).isTrue();
            String from = transition.group(1);
            String to = transition.group(2);
            if (!"[*]".equals(from)) {
                transitions.add(new String[]{from, line});
            }
            if (!"[*]".equals(to)) {
                transitions.add(new String[]{to, line});
            }
        }
        assertThat(states).as(file).isNotEmpty();
        for (String[] target : transitions) {
            assertThat(states).as("未声明状态 " + target[0] + " " + file + ": " + target[1])
                    .contains(target[0]);
        }
    }
}
