package com.qiheng.erp.ai.capability.knowledge.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.shared.text.TokenEstimator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 领域子块独立评分器：严格使用 DomainRerankPrompt，按实际模型窗口和输出余量分批，
 * 校验 ID 集合/顺序/数量/唯一性与 五档分值；失败批不把缺分当满分。
 */
public final class DomainRerankService {

    private static final Set<Double> GRADES = Set.of(1.0, 0.8, 0.6, 0.3, 0.05);
    private static final Logger log = LoggerFactory.getLogger(DomainRerankService.class);

    private final AiDomainKnowledgeProperties properties;
    private final ObjectMapper mapper;
    private final ObjectMapper strictMapper;
    private final DomainOllamaClient client;

    public DomainRerankService(AiDomainKnowledgeProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
        this.strictMapper = DomainJsonSupport.strictMapper(mapper);
        this.client = new DomainOllamaClient(properties.llm(), mapper);
    }

    /** 默认使用配置的 模型超时总预算执行评分。 */
    public DomainRerankResult score(String question, String rewrittenQuery, List<DomainRerankCandidate> candidates) {
        return score(question, rewrittenQuery, candidates, Duration.ofMillis(properties.llm().timeoutMs()));
    }

    /**
     * 分批独立评分。
     *
     * @param question       原始业务问题
     * @param rewrittenQuery 改写查询，可为空
     * @param candidates     新候选，最多按配置上限截取
     * @param timeout        本次评分总超时
     * @return 成功批分数与部分失败诊断；全部失败时 allFailed=true
     */
    public DomainRerankResult score(String question, String rewrittenQuery, List<DomainRerankCandidate> candidates,
                                    Duration timeout) {
        long started = System.nanoTime();
        String model = properties.llm().model();
        if (candidates == null || candidates.isEmpty()) {
            return new DomainRerankResult(Map.of(), List.of(), List.of(), List.of(), false, false, model, 0);
        }
        if (question == null || question.isBlank()) {
            return new DomainRerankResult(Map.of(), idsOf(candidates), List.of("问题为空，无法评分"),
                    List.of(), true, false, model, elapsed(started));
        }
        int limit = Math.min(candidates.size(), properties.rerank().candidateLimit());
        List<DomainRerankCandidate> limited = new ArrayList<>(candidates.subList(0, limit));
        long deadlineNanos = System.nanoTime() + Math.max(1, timeout.toMillis()) * 1_000_000L;
        List<List<DomainRerankCandidate>> rawBatches = buildBatches(question, rewrittenQuery, limited);
        Map<Long, Double> scores = new LinkedHashMap<>();
        List<Long> failedIds = new ArrayList<>();
        List<String> errors = new ArrayList<>();
        List<DomainRerankResult.BatchTrace> batchTraces = new ArrayList<>();
        boolean anySuccess = false;
        int batchIndex = 0;
        for (List<DomainRerankCandidate> batch : rawBatches) {
            batchIndex++;
            List<Long> ids = batch.stream().map(DomainRerankCandidate::id).toList();
            long remaining = (deadlineNanos - System.nanoTime()) / 1_000_000L;
            if (remaining <= 0) {
                failedIds.addAll(ids);
                errors.add("评分总超时，批次 " + batchIndex + " 未执行");
                batchTraces.add(new DomainRerankResult.BatchTrace(batchIndex, ids, 0, false, "TIMEOUT", 0));
                continue;
            }
            if (batch.isEmpty()) {
                continue;
            }
            int effectiveInputBudget = effectiveInputBudget();
            // 单项超限候选：先尝试去掉非必要改写上下文后重算，仍超限则明确失败。
            String batchRewritten = rewrittenQuery;
            if (batch.size() == 1 && inputTokens(question, batchRewritten, batch) > effectiveInputBudget
                    && batchRewritten != null && !batchRewritten.isBlank()) {
                batchRewritten = "";
            }
            int inputTokens = inputTokens(question, batchRewritten, batch);
            if (inputTokens > effectiveInputBudget) {
                failedIds.addAll(ids);
                errors.add("评分候选超过输入预算：" + ids);
                batchTraces.add(new DomainRerankResult.BatchTrace(batchIndex, ids, inputTokens, false,
                        "INPUT_OVER_BUDGET", 0));
                continue;
            }
            long batchStarted = System.nanoTime();
            String error = null;
            Map<Long, Double> batchScores = new LinkedHashMap<>();
            List<DomainRerankCandidate> pending = batch;
            int attempts = 1 + properties.rerank().retry();
            for (int attempt = 1; attempt <= attempts; attempt++) {
                long remainingNanos = deadlineNanos - System.nanoTime();
                if (remainingNanos <= 0) {
                    error = "TIMEOUT: 评分总超时";
                    break;
                }
                try {
                    String dataJson = dataJson(question, batchRewritten, pending);
                    String response = client.generate(DomainRerankPrompt.SYSTEM_PROMPT, dataJson, outputSchema(),
                            properties.rerank().outputReserve(),
                            Duration.ofMillis(Math.max(1, remainingNanos / 1_000_000L)));
                    // 仅完整校验通过的有序子集可保留。补评分不能覆盖前一次的分数。
                    batchScores.putAll(parseScores(response, pending));
                    pending = pending.stream().filter(item -> !batchScores.containsKey(item.id())).toList();
                    if (pending.isEmpty()) {
                        error = null;
                        break;
                    }
                    error = "领域评分缺项：" + idsOf(pending);
                } catch (RuntimeException failure) {
                    error = failure.getClass().getSimpleName() + ": " + safeMessage(failure);
                    if (deadlineNanos - System.nanoTime() <= 0) {
                        error = "TIMEOUT: " + error;
                        break;
                    }
                }
            }
            long batchElapsed = elapsed(batchStarted);
            anySuccess |= !batchScores.isEmpty();
            scores.putAll(batchScores);
            if (pending.isEmpty()) {
                batchTraces.add(new DomainRerankResult.BatchTrace(batchIndex, ids, inputTokens, true, null,
                        batchElapsed));
            } else {
                failedIds.addAll(idsOf(pending));
                errors.add("批次 " + batchIndex + " 评分失败：" + error);
                batchTraces.add(new DomainRerankResult.BatchTrace(batchIndex, ids, inputTokens, false, error,
                        batchElapsed));
                log.warn("领域评分批次失败 batch={} candidates={} errorType={}", batchIndex, ids.size(),
                        error == null ? "unknown" : error);
            }
        }
        boolean allFailed = !anySuccess;
        boolean partialFailure = anySuccess && !failedIds.isEmpty();
        return new DomainRerankResult(scores, failedIds, errors, batchTraces, allFailed, partialFailure, model,
                elapsed(started));
    }

    private List<List<DomainRerankCandidate>> buildBatches(String question, String rewrittenQuery,
                                                           List<DomainRerankCandidate> candidates) {
        int maxPerBatch = Math.min(15, properties.rerank().candidateLimit());
        int budget = effectiveInputBudget();
        List<List<DomainRerankCandidate>> batches = new ArrayList<>();
        List<DomainRerankCandidate> current = new ArrayList<>();
        for (DomainRerankCandidate candidate : candidates) {
            List<DomainRerankCandidate> trial = new ArrayList<>(current);
            trial.add(candidate);
            boolean fits = trial.size() <= maxPerBatch && inputTokens(question, rewrittenQuery, trial) <= budget;
            if (fits) {
                current = trial;
                continue;
            }
            if (!current.isEmpty()) {
                batches.add(List.copyOf(current));
                current = new ArrayList<>();
            }
            List<DomainRerankCandidate> single = List.of(candidate);
            if (single.size() <= maxPerBatch && (inputTokens(question, rewrittenQuery, single) <= budget
                    || inputTokens(question, "", single) <= budget)) {
                current = new ArrayList<>(single);
            } else {
                // 保留超限单项，由主循环记录明确失败，不静默丢弃或截断。
                batches.add(single);
            }
        }
        if (!current.isEmpty()) {
            batches.add(List.copyOf(current));
        }
        return batches;
    }

    private int effectiveInputBudget() {
        int windowBudget = properties.llm().context() - properties.rerank().outputReserve()
                - Math.max(0, properties.rerank().margin());
        return Math.min(properties.rerank().inputBudget(), windowBudget);
    }

    private int inputTokens(String question, String rewrittenQuery, List<DomainRerankCandidate> batch) {
        try {
            String data = dataJson(question, rewrittenQuery, batch);
            return TokenEstimator.estimate(DomainRerankPrompt.SYSTEM_PROMPT) + TokenEstimator.estimate(data)
                    + TokenEstimator.estimate(schemaJson());
        } catch (Exception error) {
            return Integer.MAX_VALUE;
        }
    }

    private String dataJson(String question, String rewrittenQuery, List<DomainRerankCandidate> batch) {
        ObjectNode input = mapper.createObjectNode();
        input.put("question", question);
        input.put("rewrittenQuery", rewrittenQuery == null ? "" : rewrittenQuery);
        ArrayNode array = input.putArray("candidates");
        for (DomainRerankCandidate candidate : batch) {
            ObjectNode item = array.addObject();
            item.put("id", candidate.id());
            item.put("content", candidate.content());
        }
        try {
            return mapper.writeValueAsString(input);
        } catch (Exception error) {
            throw new DomainModelException("领域评分输入序列化失败", error);
        }
    }

    private ObjectNode outputSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        schema.put("additionalProperties", false);
        ArrayNode required = schema.putArray("required");
        required.add("scores");
        ObjectNode properties = schema.putObject("properties");
        ObjectNode scores = properties.putObject("scores");
        scores.put("type", "array");
        ObjectNode items = scores.putObject("items");
        items.put("type", "object");
        items.put("additionalProperties", false);
        ArrayNode itemRequired = items.putArray("required");
        itemRequired.add("id");
        itemRequired.add("score");
        ObjectNode itemProps = items.putObject("properties");
        itemProps.putObject("id").put("type", "integer");
        ObjectNode score = itemProps.putObject("score");
        score.put("type", "number");
        score.put("minimum", 0);
        score.put("maximum", 1);
        return schema;
    }

    private String schemaJson() {
        try {
            return mapper.writeValueAsString(outputSchema());
        } catch (Exception error) {
            return "";
        }
    }

    private Map<Long, Double> parseScores(String response, List<DomainRerankCandidate> batch) {
        JsonNode root = DomainJsonSupport.parseObject(strictMapper, response, "领域评分");
        if (root.size() != 1 || !root.has("scores")) {
            throw new DomainModelException("领域评分顶层只能包含 scores");
        }
        JsonNode scoresNode = root.get("scores");
        if (scoresNode == null || !scoresNode.isArray()) {
            throw new DomainModelException("领域评分 scores 必须为数组");
        }
        if (scoresNode.isEmpty() || scoresNode.size() > batch.size()) {
            throw new DomainModelException("领域评分数量不一致：期望 " + batch.size()
                    + "，实际 " + scoresNode.size());
        }
        Map<Long, Double> scores = new LinkedHashMap<>();
        Set<Long> seen = new HashSet<>();
        int cursor = 0;
        for (int index = 0; index < scoresNode.size(); index++) {
            JsonNode item = scoresNode.get(index);
            if (item == null || !item.isObject() || item.size() != 2 || !item.has("id") || !item.has("score")) {
                throw new DomainModelException("领域评分项只能包含 id 和 score");
            }
            JsonNode idNode = item.get("id");
            if (idNode == null || !idNode.isIntegralNumber() || !idNode.canConvertToLong()) {
                throw new DomainModelException("领域评分 id 必须为整数");
            }
            long id = idNode.longValue();
            while (cursor < batch.size() && batch.get(cursor).id() != id) {
                cursor++;
            }
            if (cursor == batch.size()) {
                throw new DomainModelException("领域评分顺序或 ID 不一致：" + id);
            }
            cursor++;
            if (!seen.add(id)) {
                throw new DomainModelException("领域评分包含重复 ID：" + id);
            }
            JsonNode scoreNode = item.get("score");
            if (scoreNode == null || !scoreNode.isNumber()) {
                throw new DomainModelException("领域评分 score 必须为数值");
            }
            double score = scoreNode.doubleValue();
            if (!GRADES.contains(score)) {
                throw new DomainModelException("领域评分 score 必须为约定的五档分值");
            }
            scores.put(id, score);
        }
        return scores;
    }

    private static List<Long> idsOf(List<DomainRerankCandidate> candidates) {
        return candidates.stream().map(DomainRerankCandidate::id).toList();
    }

    private static long elapsed(long started) {
        return (System.nanoTime() - started) / 1_000_000;
    }

    private static String safeMessage(Throwable error) {
        String message = error.getMessage();
        return message == null || message.isBlank() ? error.getClass().getSimpleName()
                : message.length() > 200 ? message.substring(0, 200) : message;
    }
}
