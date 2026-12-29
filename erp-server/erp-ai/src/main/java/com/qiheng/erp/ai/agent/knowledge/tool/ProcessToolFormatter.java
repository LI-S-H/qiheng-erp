package com.qiheng.erp.ai.agent.knowledge.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessToolOutcome;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessKnowledge;
import com.qiheng.erp.ai.shared.text.TokenEstimator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 流程知识搜索工具 JSON 格式化：统一 OK/ALREADY_PRESENT/NO_HIT/ERROR 状态与固定文案；
 * 完整知识正文受 6000 Token 正文预算约束；补读 ID 与简短省略提示不计入正文预算，
 * 但整体 JSON 仍受当前模型可用上下文约束；不暴露检索分数、索引、版本或调试信息。
 */
public final class ProcessToolFormatter {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String OMIT_HINT = "以下知识因工具正文预算限制未展示，可再次调用 search_process_knowledge 并在 "
            + "knowledgeIds 中填入对应 ID。";
    private static final String INVALID_MESSAGE = "以下 ID 不存在、已停用或状态已变化，请重新搜索。";

    private ProcessToolFormatter() {
    }

    public record Formatted(String payload, List<Long> displayedIds, List<Long> omittedIds, int tokens) {
    }

    public static Formatted format(ProcessToolOutcome outcome, int maxTokens, int availableTokens) {
        if (outcome == null) {
            return error(Integer.MAX_VALUE);
        }
        if (outcome.error() != null) {
            return error(availableTokens);
        }
        if (outcome.documents().isEmpty()) {
            Map<String, Object> payload = new LinkedHashMap<>();
            if (!outcome.rehitIds().isEmpty()) {
                payload.put("status", KnowledgeToolStatus.ALREADY_PRESENT.name());
                payload.put("message", KnowledgeToolStatus.ALREADY_PRESENT_MESSAGE);
            } else {
                payload.put("status", KnowledgeToolStatus.NO_HIT.name());
                payload.put("message", KnowledgeToolStatus.NO_HIT_MESSAGE);
            }
            if (!outcome.invalidIds().isEmpty()) {
                payload.put("invalidIds", outcome.invalidIds());
                payload.put("invalidMessage", INVALID_MESSAGE);
            }
            return finish(payload, List.of(), List.of(), availableTokens);
        }
        List<ProcessKnowledge> documents = outcome.documents();
        int budget = availableTokens < 0 ? Integer.MAX_VALUE : availableTokens;
        int bodyBudget = Math.max(0, maxTokens);
        List<ProcessKnowledge> included = new ArrayList<>();
        for (ProcessKnowledge document : documents) {
            List<ProcessKnowledge> trialIncluded = new ArrayList<>(included);
            trialIncluded.add(document);
            List<ProcessKnowledge> trialOmitted = new ArrayList<>(documents);
            trialOmitted.removeAll(trialIncluded);
            Map<String, Object> trial = build(trialIncluded, trialOmitted);
            int bodyCost = TokenEstimator.estimate(body(trialIncluded));
            if (bodyCost <= bodyBudget && TokenEstimator.estimate(serialize(trial)) <= budget) {
                included = trialIncluded;
            }
        }
        List<ProcessKnowledge> omitted = new ArrayList<>(documents);
        omitted.removeAll(included);
        Map<String, Object> payload = build(included, omitted);
        String json = serialize(payload);
        if (TokenEstimator.estimate(json) > budget) {
            Map<String, Object> compact = new LinkedHashMap<>();
            compact.put("status", KnowledgeToolStatus.OK.name());
            compact.put("omittedIds", documents.stream().map(ProcessKnowledge::id).toList());
            compact.put("omittedCount", documents.size());
            compact.put("message", OMIT_HINT);
            json = serialize(compact);
            if (TokenEstimator.estimate(json) > budget) {
                json = "{\"status\":\"OK\"}";
                if (TokenEstimator.estimate(json) > budget) {
                    json = "";
                }
            }
            return new Formatted(json, List.of(), documents.stream().map(ProcessKnowledge::id).toList(),
                    TokenEstimator.estimate(json));
        }
        return new Formatted(json, included.stream().map(ProcessKnowledge::id).toList(),
                omitted.stream().map(ProcessKnowledge::id).toList(), TokenEstimator.estimate(json));
    }

    /** 工具参数错误受真实窗口约束。 */
    public static String errorPayload(String error, int availableTokens) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", KnowledgeToolStatus.ERROR.name());
        payload.put("error", error == null ? "工具参数错误" : error);
        String json = serialize(payload);
        if (availableTokens >= 0 && TokenEstimator.estimate(json) > availableTokens) {
            String brief = "{\"status\":\"ERROR\"}";
            return TokenEstimator.estimate(brief) <= availableTokens ? brief : "";
        }
        return json;
    }

    private static Formatted error(int availableTokens) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", KnowledgeToolStatus.ERROR.name());
        payload.put("message", KnowledgeToolStatus.ERROR_MESSAGE);
        return finish(payload, List.of(), List.of(), availableTokens);
    }

    private static Formatted finish(Map<String, Object> payload, List<Long> displayed, List<Long> omitted,
                                    int availableTokens) {
        String json = serialize(payload);
        if (availableTokens >= 0 && TokenEstimator.estimate(json) > availableTokens) {
            String brief = "{\"status\":\"ERROR\"}";
            json = TokenEstimator.estimate(brief) <= availableTokens ? brief : "";
        }
        return new Formatted(json, displayed, omitted, TokenEstimator.estimate(json));
    }

    private static Map<String, Object> build(List<ProcessKnowledge> included, List<ProcessKnowledge> omitted) {
        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("status", KnowledgeToolStatus.OK.name());
        payload.put("content", body(included));
        if (!omitted.isEmpty()) {
            payload.put("omittedIds", omitted.stream().map(ProcessKnowledge::id).toList());
            payload.put("omittedCount", omitted.size());
            payload.put("omittedHint", OMIT_HINT);
        }
        return payload;
    }

    /** 完整知识正文：标题 + 正文，不展示内部 ID/版本/编码/评分。 */
    private static String body(List<ProcessKnowledge> documents) {
        StringBuilder text = new StringBuilder();
        for (ProcessKnowledge document : documents) {
            if (!text.isEmpty()) {
                text.append("\n\n");
            }
            text.append(singleLine(document.name())).append('\n').append(document.content().strip());
        }
        return text.toString();
    }

    private static String singleLine(String value) {
        return value == null ? "" : value.replaceAll("\\s+", " ").strip();
    }

    private static String serialize(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception error) {
            return "{\"status\":\"ERROR\",\"message\":\"" + KnowledgeToolStatus.ERROR_MESSAGE + "\"}";
        }
    }
}
