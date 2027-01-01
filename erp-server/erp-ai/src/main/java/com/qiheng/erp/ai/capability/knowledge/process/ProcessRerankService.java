package com.qiheng.erp.ai.capability.knowledge.process;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import org.springframework.core.io.ClassPathResource;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

/** 流程五档评分。所有批次共用本轮剩余时间，任一批异常则整组结果作废。 */
final class ProcessRerankService {
    private static final Set<Double> GRADES = Set.of(1.0, 0.8, 0.6, 0.3, 0.05);
    private static final ObjectMapper MAPPER = ProcessJsonSupport.strictMapper(new ObjectMapper());
    private final ProcessOllamaClient client;
    private final int batchSize;
    private final String prompt;

    ProcessRerankService(AiProcessKnowledgeProperties properties) {
        this(new ProcessOllamaClient(properties.llm(), MAPPER), properties.fusion().batchSize());
    }

    ProcessRerankService(ProcessOllamaClient client, int batchSize) {
        this.client = client;
        this.batchSize = batchSize;
        try {
            prompt = new ClassPathResource("prompts/process-rerank.md").getContentAsString(StandardCharsets.UTF_8);
        } catch (IOException error) {
            throw new IllegalStateException("读取流程评分提示词失败", error);
        }
    }

    /** 仅发送检索摘要。返回值按知识 ID 对齐，模型顺序不参与排名。 */
    Map<Long, Double> score(String question, String rewrite, List<Candidate> pool, ProcessPrepareDeadline deadline) {
        Map<Long, Double> scores = new LinkedHashMap<>();
        for (int from = 0; from < pool.size(); from += batchSize) {
            List<Candidate> batch = pool.subList(from, Math.min(from + batchSize, pool.size()));
            ObjectNode input = MAPPER.createObjectNode();
            input.put("question", question);
            input.put("rewrittenQuery", rewrite);
            input.set("candidates", MAPPER.valueToTree(batch));
            long timeout = client.llm().timeoutMs();
            if (deadline != null) {
                timeout = Math.min(timeout, deadline.remainingMillis());
            }
            if (timeout <= 0) {
                throw new IllegalStateException("流程评分预算已耗尽");
            }
            String response = client.generate(prompt, input.toString(), schema(batch.size()),
                    client.llm().numPredict(), Duration.ofMillis(timeout));
            if (deadline != null && deadline.expired()) {
                throw new IllegalStateException("流程评分超时");
            }
            scores.putAll(parse(response, batch));
        }
        return scores;
    }

    private ObjectNode schema(int size) {
        ObjectNode schema = MAPPER.createObjectNode();
        schema.put("type", "object").put("additionalProperties", false);
        schema.putArray("required").add("scores");
        ObjectNode scores = schema.putObject("properties").putObject("scores");
        scores.put("type", "array").put("minItems", size).put("maxItems", size);
        ObjectNode item = scores.putObject("items");
        item.put("type", "object").put("additionalProperties", false);
        item.putArray("required").add("id").add("score");
        ObjectNode fields = item.putObject("properties");
        fields.putObject("id").put("type", "integer");
        fields.putObject("score").put("type", "number").put("minimum", 0.0).put("maximum", 1.0);
        return schema;
    }

    /** 数量一致仍可能是重复 ID 顶替了缺项，逐项校验归属及唯一性。 */
    static Map<Long, Double> parse(String response, List<Candidate> batch) {
        JsonNode root = ProcessJsonSupport.parseObject(MAPPER, response, "流程评分");
        JsonNode items = root.path("scores");
        if (root.size() != 1 || !items.isArray() || items.size() != batch.size()) {
            throw new IllegalArgumentException("流程评分结构或数量不符");
        }
        Set<Long> expected = batch.stream().map(Candidate::id).collect(Collectors.toSet());
        Map<Long, Double> result = new LinkedHashMap<>();
        for (JsonNode item : items) {
            JsonNode id = item.path("id");
            JsonNode score = item.path("score");
            if (item.size() != 2 || !id.isIntegralNumber() || !id.canConvertToLong()
                    || !expected.contains(id.longValue()) || result.containsKey(id.longValue())
                    || !score.isNumber() || !GRADES.contains(score.doubleValue())) {
                throw new IllegalArgumentException("流程评分 ID 或档位不符");
            }
            result.put(id.longValue(), score.doubleValue());
        }
        return result;
    }

    record Candidate(long id, String name, String knowledgeType, String description) {
    }
}
