package com.qiheng.erp.ai.capability.knowledge.process;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.qiheng.erp.ai.capability.knowledge.common.model.ConversationTurn;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.shared.text.TokenEstimator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 流程前置判断及查询改写器：严格使用方案第九节提示词与 JSON 协议，
 * 历史最多前 2 轮、1500 Token，按 2→1→0 降级；协议异常、超时、预算不足降级为原句检索。
 */
public final class ProcessQueryRewriter {

    private static final Logger log = LoggerFactory.getLogger(ProcessQueryRewriter.class);
    private static final int QUERY_OUTPUT_RESERVE = 512;
    private static final int INPUT_MARGIN = 512;
    private static final int MAX_QUERY_INPUT_CHARS = 4000;
    private static final int MAX_NAMES = 10;
    private static final int MAX_NAME_LENGTH = 64;
    private static final Pattern FORMAT_ONLY = Pattern.compile(
            "(?:请|麻烦|帮我)?(?:只)?(?:把|将)?(?:刚才|上面|以上|上次|之前|前面)?(?:的)?(?:回答|结论|内容|结果)?"
                    + "(?:改成|改为|改写成|整理成|换成|压成|压缩成|列成|概括成|总结成|用)"
                    + "(?:[一二两三四五六七八九十0-9]+(?:句话|句|条|点|段)|表格|列表|老板听得懂的话|通俗的话)"
                    + "(?:发给我|回答|说明|表达)?[。！!？?]*|换个说法[。！!？?]*");

    private final AiProcessKnowledgeProperties properties;
    private final ObjectMapper mapper;
    private final ObjectMapper strictMapper;
    private final ProcessOllamaClient client;

    public ProcessQueryRewriter(AiProcessKnowledgeProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
        this.strictMapper = ProcessJsonSupport.strictMapper(mapper);
        this.client = new ProcessOllamaClient(properties.llm(), mapper);
    }

    /**
     * 判断并改写当前用户问题。
     *
     * @param question     当前用户原始问题
     * @param recentTurns  已完成的历史轮次（工具消息/System 知识/摘要不在此处）
     * @param forceSearch  工具主动搜索或业务强制检索
     * @return 结构化判断；需要检索时包含流程名、操作名和改写查询
     */
    public ProcessQueryDecision rewrite(String question, List<ConversationTurn> recentTurns, boolean forceSearch) {
        return rewrite(question, recentTurns, forceSearch, null);
    }

    /** 在流程前置增强的整体预算内判断并改写；排队与模型请求只使用剩余时间，耗尽时降级原句检索。 */
    public ProcessQueryDecision rewrite(String question, List<ConversationTurn> recentTurns, boolean forceSearch,
                                        ProcessPrepareDeadline deadline) {
        long started = System.nanoTime();
        String normalized = normalizeQuestion(question);
        if (normalized.isEmpty()) {
            return ProcessQueryDecision.noRetrieval(properties.llm().model(), elapsed(started), 0);
        }
        if (normalized.length() > MAX_QUERY_INPUT_CHARS) {
            return fallback(normalized, "问题过长超过改写安全长度", 0, started);
        }
        if (deadline != null && deadline.expired()) {
            return fallback(normalized, "准备整体预算已耗尽", 0, started);
        }
        if (!forceSearch && FORMAT_ONLY.matcher(normalized).matches()) {
            return ProcessQueryDecision.noRetrieval(properties.llm().model(), elapsed(started), 0);
        }
        List<ConversationTurn> turns = limitedTurns(recentTurns, properties.query().historyTurns());
        turns = trimHistoryByBudget(turns, properties.query().historyTokens());
        int schemaTokens = TokenEstimator.estimate(outputSchemaJson());
        int hardLimit = properties.llm().context() - QUERY_OUTPUT_RESERVE - INPUT_MARGIN;
        String data = buildData(normalized, turns);
        int estimated = estimateInput(data, schemaTokens);
        // 模型窗口不足时按整轮 2→1→0 降级
        while (estimated > hardLimit && !turns.isEmpty()) {
            turns = List.copyOf(turns.subList(1, turns.size()));
            data = buildData(normalized, turns);
            estimated = estimateInput(data, schemaTokens);
        }
        if (estimated > hardLimit) {
            return fallback(normalized, "改写输入超过 2B 模型窗口", turns.size(), started);
        }
        try {
            long llmTimeout = properties.llm().timeoutMs();
            if (deadline != null) {
                if (deadline.expired()) {
                    return fallback(normalized, "准备整体预算已耗尽", turns.size(), started);
                }
                llmTimeout = Math.min(llmTimeout, Math.max(1L, deadline.remainingMillis()));
            }
            String response = client.generate(ProcessQueryPrompt.SYSTEM_PROMPT, data, outputSchema(),
                    QUERY_OUTPUT_RESERVE, Duration.ofMillis(llmTimeout));
            JsonNode root = ProcessJsonSupport.parseObject(strictMapper, response, "流程判断改写");
            if (root.size() != 4 || !root.has("needRetrieval") || !root.has("processNames")
                    || !root.has("operationNames") || !root.has("rewrittenQuery")) {
                throw new ProcessModelException("流程判断改写字段不符合协议");
            }
            JsonNode needNode = root.get("needRetrieval");
            if (needNode == null || !needNode.isBoolean()) {
                throw new ProcessModelException("needRetrieval 必须为布尔值");
            }
            List<String> processNames = parseNames(root.get("processNames"), "processNames");
            List<String> operationNames = parseNames(root.get("operationNames"), "operationNames");
            boolean need = needNode.booleanValue();
            JsonNode queryNode = root.get("rewrittenQuery");
            String rewritten = null;
            if (need) {
                if (queryNode == null || !queryNode.isTextual() || queryNode.asText().isBlank()) {
                    throw new ProcessModelException("需要检索时 rewrittenQuery 必须为非空字符串");
                }
                rewritten = queryNode.asText().strip();
            } else if (queryNode != null && !queryNode.isNull()) {
                throw new ProcessModelException("无需检索时 rewrittenQuery 必须为 null");
            }
            long elapsed = elapsed(started);
            if (!need && forceSearch) {
                return ProcessQueryDecision.retrieve(normalized, processNames, operationNames, true,
                        "forceSearch=true 但模型返回 false，回退原句检索", properties.llm().model(), elapsed,
                        turns.size());
            }
            if (need) {
                return ProcessQueryDecision.retrieve(rewritten, processNames, operationNames, false, null,
                        properties.llm().model(), elapsed, turns.size());
            }
            return ProcessQueryDecision.noRetrieval(properties.llm().model(), elapsed, turns.size());
        } catch (RuntimeException error) {
            log.warn("流程查询改写降级 errorType={} reason={}", error.getClass().getSimpleName(),
                    safeMessage(error));
            return fallback(normalized, error.getClass().getSimpleName() + ": " + safeMessage(error),
                    turns.size(), started);
        }
    }

    /** 判断并改写时最多携带前 N 轮已完成历史。 */
    private List<ConversationTurn> limitedTurns(List<ConversationTurn> turns, int maxTurns) {
        if (turns == null || turns.isEmpty() || maxTurns <= 0) {
            return List.of();
        }
        List<ConversationTurn> all = new ArrayList<>();
        for (ConversationTurn turn : turns) {
            if (turn != null && !turn.user().isBlank() && !turn.assistant().isBlank()) {
                all.add(turn);
            }
        }
        int from = Math.max(0, all.size() - maxTurns);
        return List.copyOf(all.subList(from, all.size()));
    }

    /** 历史预算只计算完整对话轮；从最老轮次起整轮丢弃。 */
    private List<ConversationTurn> trimHistoryByBudget(List<ConversationTurn> turns, int budgetTokens) {
        List<ConversationTurn> result = new ArrayList<>(turns);
        while (!result.isEmpty() && estimateHistory(result) > budgetTokens) {
            result.removeFirst();
        }
        return List.copyOf(result);
    }

    private int estimateHistory(List<ConversationTurn> turns) {
        try {
            ObjectNode temp = mapper.createObjectNode();
            ArrayNode history = temp.putArray("history");
            for (ConversationTurn turn : turns) {
                ObjectNode item = history.addObject();
                item.put("user", turn.user());
                item.put("assistant", turn.assistant());
            }
            return TokenEstimator.estimate(mapper.writeValueAsString(history));
        } catch (Exception error) {
            return Integer.MAX_VALUE;
        }
    }

    private List<String> parseNames(JsonNode node, String field) {
        if (node == null || !node.isArray()) {
            throw new ProcessModelException(field + " 必须为字符串数组");
        }
        List<String> names = new ArrayList<>();
        for (JsonNode item : node) {
            if (item == null || !item.isTextual()) {
                throw new ProcessModelException(field + " 只能包含字符串");
            }
            names.add(item.asText());
        }
        return ProcessQueryDecision.cleanNames(names, MAX_NAMES, MAX_NAME_LENGTH);
    }

    /** 按方案 9.4 输入格式拼接，最多包含完整历史轮次与当前用户问题。 */
    private String buildData(String question, List<ConversationTurn> turns) {
        StringBuilder data = new StringBuilder();
        if (!turns.isEmpty()) {
            data.append("【近期对话】\n\n");
            for (ConversationTurn turn : turns) {
                data.append("用户：").append(turn.user()).append('\n');
                data.append("助手：").append(turn.assistant()).append("\n\n");
            }
        }
        data.append("【当前用户问题】\n\n").append(question);
        return data.toString();
    }

    private int estimateInput(String data, int schemaTokens) {
        return TokenEstimator.estimate(ProcessQueryPrompt.SYSTEM_PROMPT) + TokenEstimator.estimate(data)
                + schemaTokens + INPUT_MARGIN;
    }

    private String outputSchemaJson() {
        try {
            return mapper.writeValueAsString(outputSchema());
        } catch (Exception error) {
            return "";
        }
    }

    private ObjectNode outputSchema() {
        ObjectNode schema = mapper.createObjectNode();
        schema.put("type", "object");
        schema.put("additionalProperties", false);
        ArrayNode required = schema.putArray("required");
        required.add("needRetrieval");
        required.add("processNames");
        required.add("operationNames");
        required.add("rewrittenQuery");
        ObjectNode props = schema.putObject("properties");
        props.putObject("needRetrieval").put("type", "boolean");
        ObjectNode processNames = props.putObject("processNames");
        processNames.put("type", "array");
        processNames.putObject("items").put("type", "string");
        ObjectNode operationNames = props.putObject("operationNames");
        operationNames.put("type", "array");
        operationNames.putObject("items").put("type", "string");
        ObjectNode query = props.putObject("rewrittenQuery");
        ArrayNode types = query.putArray("type");
        types.add("string");
        types.add("null");
        return schema;
    }

    private ProcessQueryDecision fallback(String question, String reason, int historyTurns, long started) {
        return ProcessQueryDecision.retrieve(question, List.of(), List.of(), true, reason,
                properties.llm().model(), elapsed(started), historyTurns);
    }

    private static String normalizeQuestion(String question) {
        return question == null ? "" : question.strip().replaceAll("\\s+", " ");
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
