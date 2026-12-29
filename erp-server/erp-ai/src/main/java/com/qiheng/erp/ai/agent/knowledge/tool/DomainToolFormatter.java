package com.qiheng.erp.ai.agent.knowledge.tool;

import com.qiheng.erp.ai.capability.knowledge.domain.DomainToolOutcome;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainReadResult;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainKnowledgeBlock;
import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.shared.text.TokenEstimator;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 领域知识工具结果格式化：返回结构化 JSON 文本，包含来源 ID、标题、路径、版本、正文和未展示提示；
 * 补读 ID 不占工具正文配额，完整响应仍受已知的模型硬上限约束。
 */
public final class DomainToolFormatter {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String OMIT_HINT = "未展示的块可调用 read_domain_knowledge，将 ID 填入 blockIds 读取。";

    private DomainToolFormatter() {
    }

    /** 格式化结果与本次实际展示正文的块 ID。 */
    public record Formatted(String payload, List<Long> displayedIds, List<Long> omittedIds, int tokens) {
    }

    public static Formatted formatSearch(String query, DomainToolOutcome outcome, int maxTokens) {
        return formatSearch(query, outcome, maxTokens, -1);
    }

    static Formatted formatSearch(String query, DomainToolOutcome outcome, int maxTokens, int availableTokens) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        boolean ok = outcome.error() == null && !outcome.resultBlocks().isEmpty();
        metadata.put("status", outcome.error() != null ? "ERROR" : ok ? "OK" : "NO_RESULT");
        metadata.put("trigger", "tool");
        metadata.put("query", query == null ? "" : query);
        if (outcome.trace() != null) {
            metadata.put("newIds", outcome.trace().addedIds());
            metadata.put("upgradedIds", outcome.trace().upgradedIds());
            metadata.put("rehitIds", outcome.trace().rehitIds());
        }
        if (outcome.warnings() != null && !outcome.warnings().isEmpty()) {
            metadata.put("warnings", outcome.warnings());
        }
        if (outcome.message() != null) {
            metadata.put("message", outcome.message());
        }
        if (outcome.error() != null) {
            metadata.put("error", outcome.error());
        }
        return formatBlocks(outcome.resultBlocks(), metadata, maxTokens, availableTokens);
    }

    public static Formatted formatRead(DomainReadResult result, int maxTokens) {
        return formatRead(result, maxTokens, -1);
    }

    static Formatted formatRead(DomainReadResult result, int maxTokens, int availableTokens) {
        Map<String, Object> metadata = new LinkedHashMap<>();
        if (result.error() != null && result.blocks().isEmpty()) {
            metadata.put("status", "ERROR");
        } else if (result.error() != null || !result.invalidIds().isEmpty()) {
            metadata.put("status", "PARTIAL");
        } else {
            metadata.put("status", "OK");
        }
        metadata.put("trigger", "read_tool");
        if (result.error() != null) {
            metadata.put("error", result.error());
        }
        if (!result.invalidIds().isEmpty()) {
            metadata.put("invalidIds", result.invalidIds());
            metadata.put("invalidMessage", "以下 ID 不在当前会话、已失效或版本变化，请重新搜索");
        }
        return formatBlocks(result.blocks(), metadata, maxTokens, availableTokens);
    }

    private static Formatted formatBlocks(List<DomainKnowledgeBlock> blocks, Map<String, Object> metadata,
                                          int maxTokens, int availableTokens) {
        int budget = availableTokens < 0 ? Integer.MAX_VALUE : availableTokens;
        int bodyBudget = Math.max(0, maxTokens);
        List<DomainKnowledgeBlock> source = blocks == null ? List.of() : blocks;
        List<DomainKnowledgeBlock> included = new ArrayList<>();
        Map<String, Object> base = new LinkedHashMap<>(metadata);
        // 先放带可补读 ID 的截断提示；ID 很多时仅保留预算内能列出的 ID。
        Map<String, Object> compactMap = new LinkedHashMap<>();
        compactMap.put("status", "TRUNCATED");
        compactMap.put("omittedIds", new ArrayList<>(idsOf(source)));
        compactMap.put("omittedCount", source.size());
        compactMap.put("message", "工具结果超出上下文预算，请缩小查询或使用 read_domain_knowledge 补读以下 ID。");
        String compact = compactWithinBudget(compactMap, budget);
        List<Long> compactIds = listedIds(compact);
        if (compact.isEmpty()) {
            return new Formatted("", List.of(), List.of(), 0);
        }
        Map<String, Object> initial = buildPayload(base, List.of(), source, null);
        if (TokenEstimator.estimate(serialize(initial)) > budget) {
            // 元数据过大时保留 status/error/message 核心字段。
            base = new LinkedHashMap<>();
            base.put("status", metadata.getOrDefault("status", "TRUNCATED"));
            base.put("trigger", metadata.getOrDefault("trigger", "tool"));
            if (metadata.containsKey("error")) {
                base.put("error", metadata.get("error"));
            }
            if (metadata.containsKey("message")) {
                base.put("message", metadata.get("message"));
            }
            initial = buildPayload(base, List.of(), source, null);
            if (TokenEstimator.estimate(serialize(initial)) > budget) {
                return new Formatted(compact, List.of(), compactIds, TokenEstimator.estimate(compact));
            }
        }
        // 初选时剔除仅用于指明补读和跟踪的 ID，不让候选数量挤掉可展示的正文。
        Map<String, Object> bodyBase = new LinkedHashMap<>(base);
        bodyBase.keySet().removeAll(List.of("newIds", "rehitIds", "upgradedIds"));
        for (DomainKnowledgeBlock block : source) {
            List<DomainKnowledgeBlock> trialIncluded = new ArrayList<>(included);
            trialIncluded.add(block);
            List<DomainKnowledgeBlock> trialOmitted = new ArrayList<>(source);
            trialOmitted.removeAll(trialIncluded);
            Map<String, Object> trial = buildPayload(base, trialIncluded, trialOmitted, OMIT_HINT);
            int bodyCost = TokenEstimator.estimate(serialize(buildPayload(bodyBase, trialIncluded, List.of(), null)));
            if (bodyCost <= bodyBudget && TokenEstimator.estimate(serialize(trial)) <= budget) {
                included = trialIncluded;
            }
        }
        List<DomainKnowledgeBlock> omitted = new ArrayList<>(source);
        omitted.removeAll(included);
        Map<String, Object> finalPayload = buildPayload(base, included, omitted, OMIT_HINT);
        // 提示、标题和跟踪字段过大时仅保留可补读 ID，不能让长标题绕过正文限额。
        if (TokenEstimator.estimate(serialize(finalPayload)) > bodyBudget) {
            finalPayload = buildPayload(bodyBase, included, List.of(), null);
            if (!omitted.isEmpty()) {
                finalPayload.put("omittedIds", idsOf(omitted));
                finalPayload.put("omittedCount", omitted.size());
                finalPayload.put("omittedHint", OMIT_HINT);
            }
        }
        String finalJson = serialize(finalPayload);
        while (TokenEstimator.estimate(finalJson) > budget && !omitted.isEmpty()) {
            @SuppressWarnings("unchecked")
            List<Map<String, Object>> omittedEntries = (List<Map<String, Object>>) finalPayload.get("omitted");
            if (omittedEntries == null || omittedEntries.isEmpty()) {
                break;
            }
            omittedEntries.removeLast();
            omitted.removeLast();
            finalPayload.put("listedOmittedCount", omittedEntries.size());
            finalJson = serialize(finalPayload);
        }
        if (TokenEstimator.estimate(finalJson) > budget) {
            int compactTokens = TokenEstimator.estimate(compact);
            return new Formatted(compact, List.of(), compactIds, compactTokens);
        }
        List<Long> displayed = included.stream().map(DomainKnowledgeBlock::id).toList();
        List<Long> omittedIds = omitted.stream().map(DomainKnowledgeBlock::id).toList();
        return new Formatted(finalJson, displayed, omittedIds, TokenEstimator.estimate(finalJson));
    }

    /** 工具参数错误也受真实窗口约束，未提供窗口时保持原错误信息。 */
    static String limitError(String payload, DomainKnowledgeRuntime runtime) {
        int limit = runtime == null ? -1 : runtime.availableTokens();
        if (limit < 0 || TokenEstimator.estimate(payload) <= limit) {
            return payload;
        }
        String brief = "{\"status\":\"ERROR\"}";
        return TokenEstimator.estimate(brief) <= limit ? brief : "";
    }

    private static String compactWithinBudget(Map<String, Object> compactMap, int budget) {
        @SuppressWarnings("unchecked")
        List<Long> ids = (List<Long>) compactMap.get("omittedIds");
        String candidate = serialize(compactMap);
        while (TokenEstimator.estimate(candidate) > budget && !ids.isEmpty()) {
            ids.removeLast();
            compactMap.put("listedOmittedCount", ids.size());
            candidate = serialize(compactMap);
        }
        if (TokenEstimator.estimate(candidate) <= budget) {
            return candidate;
        }
        Map<String, Object> minimal = new LinkedHashMap<>();
        minimal.put("status", "TRUNCATED");
        minimal.put("message", "工具结果超出上下文预算，请缩小查询后重新搜索。");
        candidate = serialize(minimal);
        if (TokenEstimator.estimate(candidate) <= budget) {
            return candidate;
        }
        candidate = "{\"status\":\"TRUNCATED\"}";
        return TokenEstimator.estimate(candidate) <= budget ? candidate : "";
    }

    private static List<Long> listedIds(String compact) {
        if (compact == null || compact.isBlank()) {
            return List.of();
        }
        try {
            List<Long> ids = new ArrayList<>();
            for (var node : MAPPER.readTree(compact).path("omittedIds")) {
                ids.add(node.asLong());
            }
            return List.copyOf(ids);
        } catch (Exception ignored) {
            return List.of();
        }
    }

    private static Map<String, Object> buildPayload(Map<String, Object> metadata,
                                                    List<DomainKnowledgeBlock> included,
                                                    List<DomainKnowledgeBlock> omitted, String hint) {
        Map<String, Object> payload = new LinkedHashMap<>(metadata);
        List<Map<String, Object>> blocks = new ArrayList<>();
        for (DomainKnowledgeBlock block : included) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", block.id());
            item.put("documentId", block.documentId());
            item.put("documentVersion", block.documentVersion());
            item.put("parentId", block.parentId());
            item.put("title", block.title());
            item.put("sectionPath", block.sectionPath());
            item.put("tokenCount", block.tokenCount());
            item.put("content", block.content());
            blocks.add(item);
        }
        payload.put("blocks", blocks);
        List<Map<String, Object>> omittedEntries = new ArrayList<>();
        for (DomainKnowledgeBlock block : omitted) {
            Map<String, Object> item = new LinkedHashMap<>();
            item.put("id", block.id());
            item.put("title", block.title());
            omittedEntries.add(item);
        }
        payload.put("omitted", omittedEntries);
        payload.put("omittedCount", omitted.size());
        if (!omitted.isEmpty() && hint != null) {
            payload.put("omittedHint", hint);
        }
        return payload;
    }

    private static List<Long> idsOf(List<DomainKnowledgeBlock> blocks) {
        return blocks.stream().map(DomainKnowledgeBlock::id).toList();
    }

    private static String serialize(Object value) {
        try {
            return MAPPER.writeValueAsString(value);
        } catch (Exception error) {
            return "{\"status\":\"ERROR\",\"error\":\"序列化失败\"}";
        }
    }
}
