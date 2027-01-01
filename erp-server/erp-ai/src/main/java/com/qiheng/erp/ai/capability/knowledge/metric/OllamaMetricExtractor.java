package com.qiheng.erp.ai.capability.knowledge.metric;

import com.qiheng.erp.search.gpu.LocalGpuConcurrency;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.qiheng.erp.ai.infrastructure.config.properties.AiMetricProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;

/**
 * 本地 Ollama 指标提取器。
 *
 * <p>调用 /api/generate，stream=false、think=false、temperature=0，并用 JSON Schema
 * 要求布尔值 needRetrieval 和两个词表 metrics、keywords。明确跳过时两个数组必须为空。
 * 协议异常由调用方降级为仅用原句检索。</p>
 */
public final class OllamaMetricExtractor {

    private static final Logger log = LoggerFactory.getLogger(OllamaMetricExtractor.class);
    private static final String SYSTEM_PROMPT = loadSystemPrompt();

    private static final int MAX_HINT_CHARS = 500;
    private static final int MAX_HISTORY_CHARS = 1200;

    private final AiMetricProperties.Extractor properties;
    private final ObjectMapper mapper;
    private final HttpClient httpClient;

    public OllamaMetricExtractor(AiMetricProperties properties, ObjectMapper mapper) {
        this.properties = properties.extractor();
        this.mapper = mapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.min(3000, Math.max(100, this.properties.timeoutMs()))))
                .build();
    }

    private static String loadSystemPrompt() {
        try (var input = OllamaMetricExtractor.class.getResourceAsStream("/prompts/metric-query.md")) {
            if (input == null) {
                throw new IllegalStateException("缺少指标检索提示词");
            }
            return new String(input.readAllBytes(), StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new IllegalStateException("读取指标检索提示词失败", error);
        }
    }

    /**
     * 提取指标名称和扩展关键词。
     *
     * @param question        用户原始问题
     * @param historyText     必要的近期对话，可为空
     * @param availableNames  授权范围内的可用指标名称
     * @return 校验后的提取结果
     */
    public MetricExtraction extract(String question, String historyText, List<String> availableNames) {
        return extract(question, historyText, availableNames, Duration.ofMillis(properties.timeoutMs()));
    }

    /**
     * 在剩余截止时间内提取指标；超时时间同时限制连接等待与读取。
     *
     * @param timeout 剩余时间；为空或已耗尽时拒绝发起调用
     */
    public MetricExtraction extract(String question, String historyText, List<String> availableNames,
                                    Duration timeout) {
        if (question == null || question.isBlank()) {
            return MetricExtraction.EMPTY;
        }
        if (timeout == null || timeout.isZero() || timeout.isNegative()) {
            throw new MetricExtractionException("指标提取剩余时间不足");
        }
        long timeoutMs = Math.max(1L, Math.min(properties.timeoutMs(), timeout.toMillis()));
        String prompt = buildPrompt(question.trim(), historyText, availableNames);
        ObjectNode body = mapper.createObjectNode();
        body.put("model", properties.model());
        body.put("system", SYSTEM_PROMPT);
        body.put("prompt", prompt);
        body.put("stream", false);
        body.put("think", false);
        body.set("format", outputSchema());
        ObjectNode options = body.putObject("options");
        options.put("temperature", 0);
        options.put("num_ctx", properties.context());
        long deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L;
        HttpResponse<String> response;
        LocalGpuConcurrency.Lease lease;
        try {
            lease = LocalGpuConcurrency.shared().acquire(timeoutMs);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new MetricExtractionException("指标提取排队被中断", error);
        }
        if (lease == null) {
            throw new MetricExtractionException("指标提取服务排队超时");
        }
        try {
            long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
            if (remainingMs <= 0) {
                throw new MetricExtractionException("指标提取总超时");
            }
            HttpRequest request;
            try {
                request = HttpRequest.newBuilder(URI.create(trimSlash(properties.url()) + "/api/generate"))
                        .timeout(Duration.ofMillis(remainingMs))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body),
                                StandardCharsets.UTF_8))
                        .build();
            } catch (IOException | IllegalArgumentException error) {
                throw new MetricExtractionException("指标提取请求构造失败", error);
            }
            try {
                response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (IOException error) {
                throw new MetricExtractionException("指标提取服务不可用：" + error.getClass().getSimpleName(), error);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new MetricExtractionException("指标提取调用被中断", error);
            }
        } finally {
            lease.close();
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            log.warn("指标提取服务返回非成功状态 status={}", response.statusCode());
            throw new MetricExtractionException("指标提取服务返回状态 " + response.statusCode());
        }
        try {
            JsonNode root = mapper.readTree(response.body());
            JsonNode text = root == null ? null : root.get("response");
            if (text == null || !text.isTextual()) {
                throw new MetricExtractionException("指标提取响应缺少 response 文本");
            }
            return parseAndValidate(text.asText());
        } catch (IOException error) {
            throw new MetricExtractionException("指标提取响应不是合法 JSON", error);
        }
    }

    private String buildPrompt(String question, String historyText, List<String> availableNames) {
        StringBuilder prompt = new StringBuilder();
        prompt.append("可用指标名称：");
        if (availableNames == null || availableNames.isEmpty()) {
            prompt.append("无");
        } else {
            // 提示名称必须在完整名称边界截断，不能留下半个指标名。
            List<String> included = new ArrayList<>();
            int length = 0;
            for (String name : availableNames) {
                if (name == null || name.isBlank()) {
                    continue;
                }
                String value = name.trim();
                int addition = (included.isEmpty() ? 0 : 1) + value.length();
                if (length + addition > MAX_HINT_CHARS) {
                    break;
                }
                included.add(value);
                length += addition;
            }
            prompt.append(included.isEmpty() ? "无" : String.join("、", included));
        }
        prompt.append('\n').append("必要历史：");
        if (historyText == null || historyText.isBlank()) {
            prompt.append("无");
        } else {
            String history = historyText.strip();
            if (history.length() > MAX_HISTORY_CHARS) {
                history = history.substring(history.length() - MAX_HISTORY_CHARS);
            }
            prompt.append('\n').append(history);
        }
        prompt.append('\n').append("用户问题：").append(question);
        return prompt.toString();
    }

    private ObjectNode outputSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        ObjectNode properties = schema.putObject("properties");
        properties.putObject("needRetrieval").put("type", "boolean");
        properties.set("metrics", stringArraySchema());
        properties.set("keywords", stringArraySchema());
        ArrayNode required = schema.putArray("required");
        required.add("needRetrieval");
        required.add("metrics");
        required.add("keywords");
        schema.put("additionalProperties", false);
        return schema;
    }

    private ObjectNode stringArraySchema() {
        ObjectNode array = mapper.createObjectNode();
        array.put("type", "array");
        array.put("maxItems", Math.max(1, properties.maxTerms()));
        ObjectNode item = array.putObject("items");
        item.put("type", "string");
        item.put("minLength", 1);
        item.put("maxLength", Math.max(1, properties.maxTermLength()));
        return array;
    }

    private MetricExtraction parseAndValidate(String raw) {
        String text = stripFence(raw == null ? "" : raw.strip());
        JsonNode root;
        try {
            root = mapper.reader()
                    .with(DeserializationFeature.FAIL_ON_READING_DUP_TREE_KEY)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                    .readTree(text);
        } catch (IOException error) {
            throw new MetricExtractionException("指标提取输出不是合法 JSON", error);
        }
        if (root == null || !root.isObject()) {
            throw new MetricExtractionException("指标提取输出必须为 JSON 对象");
        }
        var fields = root.fieldNames();
        while (fields.hasNext()) {
            String name = fields.next();
            if (!"needRetrieval".equals(name) && !"metrics".equals(name) && !"keywords".equals(name)) {
                throw new MetricExtractionException("指标提取输出包含额外字段：" + name);
            }
        }
        JsonNode needNode = root.get("needRetrieval");
        JsonNode metricsNode = root.get("metrics");
        JsonNode keywordsNode = root.get("keywords");
        if (needNode == null || !needNode.isBoolean()) {
            throw new MetricExtractionException("指标提取输出缺少 needRetrieval 布尔值");
        }
        if (metricsNode == null || !metricsNode.isArray() || keywordsNode == null || !keywordsNode.isArray()) {
            throw new MetricExtractionException("指标提取输出缺少 metrics/keywords 数组");
        }
        boolean needRetrieval = needNode.booleanValue();
        List<String> metrics = readTerms(metricsNode, "metrics");
        List<String> keywords = readTerms(keywordsNode, "keywords");
        if (!needRetrieval && (!metricsNode.isEmpty() || !keywordsNode.isEmpty())) {
            throw new MetricExtractionException("needRetrieval=false 但 metrics/keywords 非空，协议冲突");
        }
        return new MetricExtraction(metrics, keywords, needRetrieval);
    }

    private List<String> readTerms(JsonNode array, String field) {
        if (array.size() > properties.maxTerms()) {
            throw new MetricExtractionException(field + " 数量超过上限：" + properties.maxTerms());
        }
        Set<String> terms = new LinkedHashSet<>();
        for (JsonNode item : array) {
            if (item == null || !item.isTextual()) {
                throw new MetricExtractionException(field + " 必须全部为字符串");
            }
            String value = item.asText().trim();
            if (value.isEmpty()) {
                continue;
            }
            if (value.length() > properties.maxTermLength()) {
                throw new MetricExtractionException(field + " 单一项长度超过上限：" + properties.maxTermLength());
            }
            terms.add(value);
        }
        return List.copyOf(new ArrayList<>(terms));
    }

    private static String stripFence(String value) {
        if (!value.startsWith("```")) {
            return value;
        }
        int firstBreak = value.indexOf('\n');
        if (firstBreak > 0) {
            value = value.substring(firstBreak + 1);
        } else {
            int start = 3;
            while (start < value.length() && Character.isLetter(value.charAt(start))) {
                start++;
            }
            value = value.substring(start);
        }
        value = value.strip();
        if (value.endsWith("```")) {
            value = value.substring(0, value.length() - 3);
        }
        return value.strip();
    }

    private static String trimSlash(String url) {
        if (url == null) {
            return "";
        }
        String value = url.trim();
        while (value.endsWith("/")) {
            value = value.substring(0, value.length() - 1);
        }
        return value;
    }
}
