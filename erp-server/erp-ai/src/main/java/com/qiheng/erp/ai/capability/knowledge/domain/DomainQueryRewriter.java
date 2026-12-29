package com.qiheng.erp.ai.capability.knowledge.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.shared.text.TokenEstimator;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Pattern;

/**
 * 领域判断及查询改写器：严格使用 DomainQueryPrompt，输入历史/问题全部 JSON 序列化为数据，
 * 不拼进 System；协议异常、超时、预算不足和 forceSearch 误判 false 均降级为原句双路。
 */
public final class DomainQueryRewriter {

    private static final Logger log = LoggerFactory.getLogger(DomainQueryRewriter.class);
    private static final int QUERY_OUTPUT_RESERVE = 512;
    private static final int MAX_QUERY_INPUT_CHARS = 4000;

    // 整句命中才能跳过，避免「改成两句，再分析原因」这样的混合任务被截断。
    private static final Pattern FORMAT_ONLY = Pattern.compile(
            "(?:请|麻烦|帮我)?(?:只)?(?:把|将)?(?:刚才|上面|以上|上次|之前|前面)?(?:的)?(?:回答|结论|内容|结果)?"
                    + "(?:改成|改为|改写成|整理成|换成|压成|压缩成|列成|概括成|总结成|用)"
                    + "(?:[一二两三四五六七八九十0-9]+(?:句话|句|条|点|段)|表格|列表|老板听得懂的话|通俗的话)"
                    + "(?:发给我|回答|说明|表达)?[。！!？?]*|换个说法[。！!？?]*");
    private static final Pattern DATE_ONLY = Pattern.compile(
            "(?:那|再)?(?:换成|改成|只看|看)?(?:昨天|今天|前天|去年同期|[本上这去](?:周|月|季度|年))(?:呢)?[？?。]*");
    private static final Pattern DATA_REQUEST = Pattern.compile(
            "^(?:请|帮我)?(?:查|列出|统计|算|显示|获取|看一下).*(?:量|额|数|库存|金额|单价|排行|明细|报表)[。？?]*$");
    private static final Pattern EXPLANATION = Pattern.compile("原因|为什么|为何|怎么|分析|解释|建议|风险|影响|区别|如何|是否");

    private final AiDomainKnowledgeProperties properties;
    private final ObjectMapper mapper;
    private final ObjectMapper strictMapper;
    private final DomainOllamaClient client;

    public DomainQueryRewriter(AiDomainKnowledgeProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
        this.strictMapper = DomainJsonSupport.strictMapper(mapper);
        this.client = new DomainOllamaClient(properties.llm(), mapper);
    }

    /**
     * 判断并改写查询。
     *
     * @param question     当前用户原始问题
     * @param recentMessages 检查点中的近期消息，仅提取已完成 USER_INPUT + ASSISTANT_FINAL 轮
     * @param knownTopics  已有标题仅保留调用兼容，不送入模型
     * @param forceSearch  智能体工具或业务强制要求搜索
     * @return 结构化判断与改写；降级时保证 needRetrieval=true 且 rewrittenQuery 为原句
     */
    public DomainQueryDecision rewrite(String question, List<Message> recentMessages, List<String> knownTopics,
                                       boolean forceSearch) {
        long started = System.nanoTime();
        String normalizedQuestion = normalizeQuestion(question);
        if (normalizedQuestion.isEmpty()) {
            return DomainQueryDecision.retrieve("", false, null, properties.llm().model(), 0);
        }
        if (normalizedQuestion.length() > MAX_QUERY_INPUT_CHARS) {
            return fallback(normalizedQuestion, "问题过长超过改写安全长度", started);
        }
        List<HistoryTurn> turns = completedTurns(recentMessages, normalizedQuestion,
                properties.query().historyTurns());
        if (!forceSearch && skipFollowUp(normalizedQuestion, turns)) {
            return DomainQueryDecision.noRetrieval(properties.llm().model(), elapsed(started));
        }
        // 仅在明确切换话题且没有回指时舍弃上文。先判意图，避免长回复挤掉上一轮取数意图。
        boolean switchTopic = normalizedQuestion.startsWith("先不谈") || normalizedQuestion.startsWith("换个话题");
        boolean refersBack = normalizedQuestion.matches(".*(那|这|前面|刚才|之前|它|上述|前者|后者).*");
        turns = forceSearch || (switchTopic && !refersBack)
                ? List.of() : trimHistory(turns, properties.query().historyTokens());
        int schemaTokens = TokenEstimator.estimate(outputSchemaJson());
        int hardLimit = properties.llm().context() - QUERY_OUTPUT_RESERVE - Math.max(0, properties.rerank().margin());
        ObjectNode data = buildData(normalizedQuestion, turns, forceSearch);
        String dataJson;
        try {
            dataJson = mapper.writeValueAsString(data);
        } catch (Exception error) {
            return fallback(normalizedQuestion, "改写输入序列化失败", started);
        }
        int estimated = estimateQueryInput(dataJson, schemaTokens);
        // 按完整轮从 2 降 1 再降 0，每一步重新估算完整请求。
        while (estimated > hardLimit && !turns.isEmpty()) {
            turns = List.copyOf(turns.subList(1, turns.size()));
            try {
                data = buildData(normalizedQuestion, turns, forceSearch);
                dataJson = mapper.writeValueAsString(data);
            } catch (Exception error) {
                return fallback(normalizedQuestion, "改写输入序列化失败", started);
            }
            estimated = estimateQueryInput(dataJson, schemaTokens);
        }
        if (estimated > hardLimit) {
            return fallback(normalizedQuestion, "改写输入超过 2B 模型窗口", started);
        }
        try {
            String response = client.generate(DomainQueryPrompt.SYSTEM_PROMPT, dataJson, outputSchema(),
                    QUERY_OUTPUT_RESERVE, Duration.ofMillis(properties.llm().timeoutMs()));
            JsonNode root = DomainJsonSupport.parseObject(strictMapper, response, "领域判断改写");
            if (root.size() != 2 || !root.has("needRetrieval") || !root.has("rewrittenQuery")) {
                throw new DomainModelException("领域判断改写字段不符合协议");
            }
            JsonNode needNode = root.get("needRetrieval");
            if (needNode == null || !needNode.isBoolean()) {
                throw new DomainModelException("needRetrieval 必须为布尔值");
            }
            boolean need = needNode.booleanValue();
            JsonNode queryNode = root.get("rewrittenQuery");
            String rewritten = null;
            if (need) {
                if (queryNode == null || !queryNode.isTextual() || queryNode.asText().isBlank()) {
                    throw new DomainModelException("需要检索时 rewrittenQuery 必须为非空字符串");
                }
                rewritten = queryNode.asText().strip();
            } else {
                if (queryNode != null && !queryNode.isNull()) {
                    throw new DomainModelException("无需检索时 rewrittenQuery 必须为 null");
                }
            }
            long elapsed = elapsed(started);
            if (!need && forceSearch) {
                return DomainQueryDecision.retrieve(normalizedQuestion, true,
                        "forceSearch=true 但模型返回 false，回退原句检索", properties.llm().model(), elapsed);
            }
            if (need) {
                return DomainQueryDecision.retrieve(rewritten, false, null, properties.llm().model(), elapsed);
            }
            return DomainQueryDecision.noRetrieval(properties.llm().model(), elapsed);
        } catch (RuntimeException error) {
            log.warn("领域查询改写降级 errorType={} reason={}", error.getClass().getSimpleName(),
                    safeMessage(error));
            return fallback(normalizedQuestion, error.getClass().getSimpleName() + ": " + safeMessage(error),
                    started);
        }
    }

    /** 把检查点消息压缩为最近已完成 USER_INPUT + ASSISTANT_FINAL 轮，排除当前问题重复输入和工具消息。 */
    List<HistoryTurn> completedTurns(List<Message> messages, String currentQuestion, int maxTurns) {
        if (messages == null || messages.isEmpty() || maxTurns <= 0) {
            return List.of();
        }
        List<HistoryTurn> all = new ArrayList<>();
        String pendingUser = null;
        for (Message message : messages) {
            if (message instanceof UserMessage user) {
                pendingUser = user.getText() == null ? null : user.getText().strip();
            } else if (message instanceof AssistantMessage assistant) {
                if (assistant.hasToolCalls() || assistant.getText() == null || assistant.getText().isBlank()) {
                    continue;
                }
                if (pendingUser != null && !pendingUser.isBlank()) {
                    all.add(new HistoryTurn(pendingUser, assistant.getText().strip()));
                    pendingUser = null;
                }
            } else if (message instanceof ToolResponseMessage) {
                // 工具消息不进入领域判断历史；保留 pendingUser 等待最终回答配对。
            }
        }
        if (!all.isEmpty() && all.getLast().user().equals(currentQuestion)) {
            all.removeLast();
        }
        int from = Math.max(0, all.size() - maxTurns);
        return List.copyOf(all.subList(from, all.size()));
    }

    private List<HistoryTurn> trimHistory(List<HistoryTurn> turns, int budgetTokens) {
        List<HistoryTurn> result = new ArrayList<>(turns);
        while (!result.isEmpty() && estimateHistory(result) > budgetTokens) {
            result.removeFirst();
        }
        return List.copyOf(result);
    }

    private int estimateHistory(List<HistoryTurn> turns) {
        try {
            ObjectNode temp = mapper.createObjectNode();
            ArrayNode history = temp.putArray("history");
            for (HistoryTurn turn : turns) {
                ObjectNode item = history.addObject();
                item.put("user", turn.user());
                item.put("assistant", turn.assistant());
            }
            return TokenEstimator.estimate(mapper.writeValueAsString(history));
        } catch (Exception error) {
            return Integer.MAX_VALUE;
        }
    }

    private boolean skipFollowUp(String question, List<HistoryTurn> turns) {
        if (FORMAT_ONLY.matcher(question).matches()) {
            return true;
        }
        if (turns.isEmpty()) {
            return false;
        }
        String last = turns.getLast().user();
        return DATE_ONLY.matcher(question).matches() && DATA_REQUEST.matcher(last).matches()
                && !EXPLANATION.matcher(last).find();
    }

    private ObjectNode buildData(String question, List<HistoryTurn> turns, boolean forceSearch) {
        ObjectNode data = mapper.createObjectNode();
        data.put("forceSearch", forceSearch);
        ArrayNode history = data.putArray("history");
        for (HistoryTurn turn : turns) {
            ObjectNode item = history.addObject();
            item.put("user", turn.user());
            item.put("assistant", turn.assistant());
        }
        data.put("question", question);
        return data;
    }

    private int estimateQueryInput(String dataJson, int schemaTokens) {
        return TokenEstimator.estimate(DomainQueryPrompt.SYSTEM_PROMPT) + TokenEstimator.estimate(dataJson)
                + schemaTokens + Math.max(0, properties.rerank().margin());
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
        required.add("rewrittenQuery");
        ObjectNode props = schema.putObject("properties");
        props.putObject("needRetrieval").put("type", "boolean");
        ObjectNode query = props.putObject("rewrittenQuery");
        ArrayNode types = query.putArray("type");
        types.add("string");
        types.add("null");
        return schema;
    }

    private DomainQueryDecision fallback(String question, String reason, long started) {
        return DomainQueryDecision.retrieve(question, true, reason, properties.llm().model(), elapsed(started));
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

    /** 一轮已完成的对话。 */
    record HistoryTurn(String user, String assistant) {
    }
}
