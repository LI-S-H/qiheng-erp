package com.qiheng.erp.ai.agent.knowledge.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricToolOutcome;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDefinition;
import com.qiheng.erp.ai.capability.knowledge.metric.domain.MetricDependency;
import com.qiheng.erp.ai.shared.text.TokenEstimator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 指标搜索工具 JSON 格式化：只返回状态必要字段，不暴露检索分数、索引或内部调试信息；
 * 完整定义计入 6000 Token 工具正文预算，超出时只保留可再次按 ID 搜索的短提示。
 */
public final class MetricToolFormatter {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String OMIT_HINT = "其余指标因工具正文预算限制未展开，可调用 search_metric_knowledge 输入对应指标 ID 再次查询。";

    private MetricToolFormatter() {
    }

    public record Formatted(String payload, List<Long> displayedIds, List<Long> omittedIds, int tokens) {
    }

    public static Formatted format(MetricToolOutcome outcome, int maxTokens, int availableTokens) {
        Map<String, Object> payload = new LinkedHashMap<>();
        if (outcome.error() != null) {
            payload.put("status", KnowledgeToolStatus.ERROR.name());
            payload.put("message", KnowledgeToolStatus.ERROR_MESSAGE);
            return finish(payload, List.of(), List.of(), Integer.MAX_VALUE);
        }
        if (!outcome.definitions().isEmpty()) {
            payload.put("status", KnowledgeToolStatus.OK.name());
        } else if (outcome.alreadyPresent()) {
            payload.put("status", KnowledgeToolStatus.ALREADY_PRESENT.name());
            payload.put("message", KnowledgeToolStatus.ALREADY_PRESENT_MESSAGE);
            return finish(payload, List.of(), List.of(), Integer.MAX_VALUE);
        } else {
            payload.put("status", KnowledgeToolStatus.NO_HIT.name());
            payload.put("message", KnowledgeToolStatus.NO_HIT_MESSAGE);
            return finish(payload, List.of(), List.of(), Integer.MAX_VALUE);
        }
        List<MetricDefinition> definitions = outcome.definitions();
        int budget = availableTokens < 0 ? Integer.MAX_VALUE : availableTokens;
        int bodyBudget = Math.max(0, maxTokens);
        List<MetricDefinition> included = new ArrayList<>();
        Map<String, Object> base = new LinkedHashMap<>(payload);
        for (MetricDefinition definition : definitions) {
            List<MetricDefinition> trialIncluded = new ArrayList<>(included);
            trialIncluded.add(definition);
            List<MetricDefinition> trialOmitted = new ArrayList<>(definitions);
            trialOmitted.removeAll(trialIncluded);
            Map<String, Object> trial = build(base, trialIncluded, trialOmitted);
            int bodyCost = TokenEstimator.estimate(serialize(build(base, trialIncluded, List.of())));
            if (bodyCost <= bodyBudget && TokenEstimator.estimate(serialize(trial)) <= budget) {
                included = trialIncluded;
            }
        }
        List<MetricDefinition> omitted = new ArrayList<>(definitions);
        omitted.removeAll(included);
        Map<String, Object> finalPayload = build(base, included, omitted);
        String json = serialize(finalPayload);
        if (TokenEstimator.estimate(json) > budget || TokenEstimator.estimate(json) > bodyBudget + 400) {
            Map<String, Object> compact = new LinkedHashMap<>();
            compact.put("status", KnowledgeToolStatus.OK.name());
            compact.put("metrics", List.of());
            compact.put("omittedIds", definitions.stream().map(MetricDefinition::id).toList());
            compact.put("omittedHint", OMIT_HINT);
            json = serialize(compact);
            if (TokenEstimator.estimate(json) > budget) {
                Map<String, Object> minimal = new LinkedHashMap<>();
                minimal.put("status", KnowledgeToolStatus.OK.name());
                minimal.put("omittedHint", OMIT_HINT);
                json = serialize(minimal);
            }
            if (TokenEstimator.estimate(json) > budget) {
                json = "{\"status\":\"OK\"}";
            }
            return new Formatted(json, List.of(), definitions.stream().map(MetricDefinition::id).toList(),
                    TokenEstimator.estimate(json));
        }
        List<Long> displayed = included.stream().map(MetricDefinition::id).toList();
        List<Long> omittedIds = omitted.stream().map(MetricDefinition::id).toList();
        return new Formatted(json, displayed, omittedIds, TokenEstimator.estimate(json));
    }

    private static Formatted finish(Map<String, Object> payload, List<Long> displayed, List<Long> omitted,
                                    int budget) {
        String json = serialize(payload);
        if (TokenEstimator.estimate(json) > budget) {
            json = "{\"status\":\"ERROR\",\"message\":\"" + KnowledgeToolStatus.ERROR_MESSAGE + "\"}";
        }
        return new Formatted(json, displayed, omitted, TokenEstimator.estimate(json));
    }

    private static Map<String, Object> build(Map<String, Object> base, List<MetricDefinition> included,
                                             List<MetricDefinition> omitted) {
        Map<String, Object> payload = new LinkedHashMap<>(base);
        List<Map<String, Object>> metrics = new ArrayList<>();
        for (MetricDefinition definition : included) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", definition.id());
            item.put("name", definition.name());
            item.put("description", definition.description());
            item.put("formula", definition.formula());
            item.put("unit", definition.unit());
            item.put("requirements", definition.requirements());
            List<Map<String, Object>> dependencies = new ArrayList<>();
            for (MetricDependency dependency : definition.dependencies()) {
                Map<String, Object> dep = new LinkedHashMap<>();
                dep.put("name", dependency.name());
                dep.put("tables", dependency.tables());
                dep.put("acquisition", dependency.acquisition());
                dependencies.add(dep);
            }
            item.put("dependencies", dependencies);
            item.put("version", definition.version());
            metrics.add(item);
        }
        payload.put("metrics", metrics);
        if (!omitted.isEmpty()) {
            payload.put("omittedIds", omitted.stream().map(MetricDefinition::id).toList());
            payload.put("omittedCount", omitted.size());
            payload.put("omittedHint", OMIT_HINT);
        }
        return payload;
    }

    private static String serialize(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception error) {
            return "{\"status\":\"ERROR\",\"message\":\"当前知识检索服务暂时不可用，请稍后重试。\"}";
        }
    }
}
