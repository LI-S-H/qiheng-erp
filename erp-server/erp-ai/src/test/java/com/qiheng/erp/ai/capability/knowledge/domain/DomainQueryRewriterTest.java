package com.qiheng.erp.ai.capability.knowledge.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.qiheng.erp.ai.agent.knowledge.context.KnowledgeConversationHistory;
import com.qiheng.erp.ai.capability.knowledge.common.model.ConversationTurn;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.assertj.core.api.Assertions.assertThat;

class DomainQueryRewriterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AiDomainKnowledgeProperties properties(int port, int historyTokens, int topicTokens) {
        return new AiDomainKnowledgeProperties(true, "ai_domain_knowledge",
                new AiDomainKnowledgeProperties.Embedding("qwen3-embedding:0.6b", 1024, 8,
                        "http://127.0.0.1:" + port, 5000),
                new AiDomainKnowledgeProperties.Chunking("domain-v1", 2000, 512, 64, 2),
                new AiDomainKnowledgeProperties.Query(2, historyTokens, topicTokens),
                new AiDomainKnowledgeProperties.Retrieval(15, 100, 5000),
                new AiDomainKnowledgeProperties.Fusion(5, 0.2, 0.3, 0.2, 0.3, 0.4, 0.60),
                new AiDomainKnowledgeProperties.Llm("qwen3.5:2b-erp-10k", 10240, false, 0,
                        "http://127.0.0.1:" + port, 5000, 512),
                new AiDomainKnowledgeProperties.Rerank(15, 8500, 1024, 716, 1),
                new AiDomainKnowledgeProperties.Parent(0.70, 400),
                new AiDomainKnowledgeProperties.Context(17000, 2000, 6000),
                new AiDomainKnowledgeProperties.Sync(300));
    }

    @Test
    void callsModelWithExactPromptJsonDataAndOptions() throws Exception {
        List<JsonNode> requests = new ArrayList<>();
        HttpServer server = server(exchange -> {
            requests.add(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            respond(exchange, "{\"needRetrieval\":true,\"rewrittenQuery\":\"分析供应商供货批量对库存积压的影响。\"}");
        });
        try {
            var rewriter = new DomainQueryRewriter(properties(server.getAddress().getPort(), 1500, 512), MAPPER);
            var decision = rewriter.rewrite("那供应商这边呢？",
                    List.of(new ConversationTurn("为什么仓库里这么多货卖不掉？", "可以从需求和采购两端检查积压。")),
                    List.of("库存积压的形成原因"), false);
            assertThat(decision.needRetrieval()).isTrue();
            assertThat(decision.rewrittenQuery()).isEqualTo("分析供应商供货批量对库存积压的影响。");
            assertThat(decision.degraded()).isFalse();
            assertThat(requests).hasSize(1);
            JsonNode request = requests.getFirst();
            assertThat(request.get("system").asText()).isEqualTo(DomainQueryPrompt.SYSTEM_PROMPT);
            assertThat(request.get("model").asText()).isEqualTo("qwen3.5:2b-erp-10k");
            assertThat(request.get("stream").asBoolean()).isFalse();
            assertThat(request.get("think").asBoolean()).isFalse();
            assertThat(request.get("format").get("additionalProperties").asBoolean()).isFalse();
            assertThat(request.get("options").get("temperature").asDouble()).isZero();
            assertThat(request.get("options").get("num_ctx").asInt()).isEqualTo(10240);
            assertThat(request.get("options").get("num_predict").asInt()).isEqualTo(512);
            JsonNode data = MAPPER.readTree(request.get("prompt").asText());
            assertThat(data.get("question").asText()).isEqualTo("那供应商这边呢？");
            assertThat(data.get("forceSearch").asBoolean()).isFalse();
            assertThat(data.get("history").get(0).get("user").asText()).isEqualTo("为什么仓库里这么多货卖不掉？");
            assertThat(data.has("knownTopics")).isFalse();
            assertThat(request.get("system").asText()).doesNotContain("那供应商这边呢");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void handlesCancelBypassForceSearchAndProtocolAnomaliesAsFallback() throws Exception {
        Queue<String> responses = new ConcurrentLinkedQueue<>();
        HttpServer server = server(exchange -> {
            new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String next = responses.poll();
            if (next == null) {
                respond(exchange, "{}");
            } else if (next.startsWith("HTTP")) {
                send(exchange, Integer.parseInt(next.substring(4)), "{\"error\":\"boom\"}");
            } else {
                respond(exchange, next);
            }
        });
        try {
            var rewriter = new DomainQueryRewriter(properties(server.getAddress().getPort(), 1500, 512), MAPPER);
            responses.add("{\"needRetrieval\":false,\"rewrittenQuery\":null}");
            var skip = rewriter.rewrite("查昨天销售额", List.of(), List.of(), false);
            assertThat(skip.needRetrieval()).isFalse();
            assertThat(skip.rewrittenQuery()).isNull();
            assertThat(skip.degraded()).isFalse();

            // forceSearch=true 模型误判 false：回退原句检索，不当成正常无需检索
            responses.add("{\"needRetrieval\":false,\"rewrittenQuery\":null}");
            var forced = rewriter.rewrite("查昨天销售额", List.of(), List.of(), true);
            assertThat(forced.needRetrieval()).isTrue();
            assertThat(forced.rewrittenQuery()).isEqualTo("查昨天销售额");
            assertThat(forced.degraded()).isTrue();

            // true/null、false/字符串、缺字段、额外解释、尾随文字均视为协议异常降级原句
            List<String> anomalies = List.of(
                    "{\"needRetrieval\":true,\"rewrittenQuery\":null}",
                    "{\"needRetrieval\":false,\"rewrittenQuery\":\"不应有\"}",
                    "{\"needRetrieval\":true}",
                    "{\"needRetrieval\":true,\"rewrittenQuery\":\"改写\",\"extra\":1}",
                    "{\"needRetrieval\":true,\"rewrittenQuery\":\"改写\"} 解释",
                    "{\"needRetrieval\":\"true\",\"rewrittenQuery\":\"改写\"}",
                    "HTTP500",
                    "not json");
            for (String anomaly : anomalies) {
                responses.add(anomaly);
                var decision = rewriter.rewrite("原问题内容", List.of(), List.of(), false);
                assertThat(decision.needRetrieval()).isTrue();
                assertThat(decision.rewrittenQuery()).isEqualTo("原问题内容");
                assertThat(decision.degraded()).isTrue();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void extractsOnlyCompletedTurnsAndEnforcesHistoryTopicAndLengthBudgets() throws Exception {
        List<JsonNode> requests = new ArrayList<>();
        HttpServer server = server(exchange -> {
            requests.add(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            respond(exchange, "{\"needRetrieval\":false,\"rewrittenQuery\":null}");
        });
        try {
            int port = server.getAddress().getPort();
            var rewriter = new DomainQueryRewriter(properties(port, 1500, 512), MAPPER);
            List<org.springframework.ai.chat.messages.Message> messages = List.of(
                    new SystemMessage("系统提示"),
                    new UserMessage("旧问题"),
                    new AssistantMessage("旧回答"),
                    new UserMessage("工具轮问题"),
                    AssistantMessage.builder().content("先查数据")
                            .toolCalls(List.of(new AssistantMessage.ToolCall("c1", "function", "query", "{}")))
                            .build(),
                    ToolResponseMessage.builder().responses(List.of(
                            new ToolResponseMessage.ToolResponse("c1", "query", "结果"))).build(),
                    new AssistantMessage("工具轮最终回答"),
                    new UserMessage("当前问题"));
            rewriter.rewrite("当前问题", KnowledgeConversationHistory.completedTurns(messages, "当前问题"),
                    List.of("主题一", "主题二"), false);
            JsonNode history = MAPPER.readTree(requests.get(0).get("prompt").asText()).get("history");
            assertThat(history).hasSize(2);
            assertThat(history.get(0).get("user").asText()).isEqualTo("旧问题");
            assertThat(history.get(1).get("user").asText()).isEqualTo("工具轮问题");
            assertThat(MAPPER.readTree(requests.get(0).get("prompt").asText()).has("knownTopics")).isFalse();

            // 历史预算只保留最近完整轮
            var tightHistory = new DomainQueryRewriter(properties(port, 20, 512), MAPPER);
            tightHistory.rewrite("当前问题", KnowledgeConversationHistory.completedTurns(messages, "当前问题"),
                    List.of("主题"), false);
            JsonNode trimmed = MAPPER.readTree(requests.get(1).get("prompt").asText()).get("history");
            assertThat(trimmed).hasSize(1);

            // 已有知识标题不作为新的检索意图。
            rewriter.rewrite("先不谈库存，客户信用额度如何核算？",
                    KnowledgeConversationHistory.completedTurns(messages, "先不谈库存，客户信用额度如何核算？"),
                    List.of("库存积压"), false);
            JsonNode standalone = MAPPER.readTree(requests.get(2).get("prompt").asText());
            assertThat(standalone.has("knownTopics")).isFalse();
            assertThat(standalone.get("history")).isEmpty();

            rewriter.rewrite("先不谈价格，那批了以后呢？",
                    KnowledgeConversationHistory.completedTurns(messages, "先不谈价格，那批了以后呢？"),
                    List.of(), false);
            assertThat(MAPPER.readTree(requests.get(3).get("prompt").asText()).get("history")).hasSize(2);

            // 超长问题不进入模型，直接降级原句
            int before = requests.size();
            var tooLong = rewriter.rewrite("长".repeat(4001), List.of(), List.of(), false);
            assertThat(tooLong.needRetrieval()).isTrue();
            assertThat(tooLong.degraded()).isTrue();
            assertThat(requests).hasSize(before);
        } finally {
            server.stop(0);
        }
    }

    private HttpServer server(Handler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/generate", exchange -> {
            try {
                handler.handle(exchange);
            } catch (RuntimeException error) {
                send(exchange, 500, "{\"error\":\"test\"}");
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    @Test
    void onlyPureEditsAndDateChangesAfterDataRequestsSkipTheModel() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = server(exchange -> {
            calls.incrementAndGet();
            respond(exchange, "{\"needRetrieval\":true,\"rewrittenQuery\":\"业务解释\"}");
        });
        try {
            var rewriter = new DomainQueryRewriter(properties(server.getAddress().getPort(), 1500, 512), MAPPER);
            List<ConversationTurn> history = List.of(new ConversationTurn("查本周销售出库量", "十件"));
            for (String question : List.of("改成两句话", "只把上面的内容改成表格。", "那上周呢？", "换成老板听得懂的话")) {
                assertThat(rewriter.rewrite(question, history, List.of("采购退货"), false).needRetrieval()).isFalse();
            }
            List<ConversationTurn> longHistory = List.of(new ConversationTurn("查本周销售出库量", "正文".repeat(2000)));
            assertThat(rewriter.rewrite("昨天呢？", longHistory, List.of(), false).needRetrieval()).isFalse();
            assertThat(calls.get()).isZero();
            for (String question : List.of("改成两句话，再讲讲为什么", "那上周为什么更低？", "那批了以后呢？")) {
                assertThat(rewriter.rewrite(question, history, List.of(), false).needRetrieval()).isTrue();
            }
            assertThat(rewriter.rewrite("那上周呢？", List.of(new ConversationTurn("查一下为什么销售下降", "待核实")),
                    List.of(), false).needRetrieval()).isTrue();
            assertThat(rewriter.rewrite("改成两句话", history, List.of(), true).needRetrieval()).isTrue();
            assertThat(calls.get()).isEqualTo(5);
        } finally {
            server.stop(0);
        }
    }

    private static void respond(HttpExchange exchange, String responseText) throws IOException {
        String body = MAPPER.writeValueAsString(java.util.Map.of("response", responseText));
        send(exchange, 200, body);
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private interface Handler {
        void handle(HttpExchange exchange) throws IOException;
    }
}
