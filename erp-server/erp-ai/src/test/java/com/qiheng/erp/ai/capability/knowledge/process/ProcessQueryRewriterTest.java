package com.qiheng.erp.ai.capability.knowledge.process;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.common.model.ConversationTurn;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;

class ProcessQueryRewriterTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AiProcessKnowledgeProperties properties(int port, int historyTokens, int context, int timeoutMs) {
        return new AiProcessKnowledgeProperties(true, "ai_process_knowledge",
                new AiProcessKnowledgeProperties.Embedding("qwen3-embedding:0.6b", 1024, 8,
                        "http://127.0.0.1:" + port, 5000),
                new AiProcessKnowledgeProperties.Query(2, historyTokens),
                null, null,
                new AiProcessKnowledgeProperties.Llm("qwen3.5:2b-erp-10k", context, false, 0,
                        "http://127.0.0.1:" + port, timeoutMs, 1024),
                null, null);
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

    private static void respond(HttpExchange exchange, String responseText) throws IOException {
        send(exchange, 200, MAPPER.writeValueAsString(java.util.Map.of("response", responseText)));
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    @Test
    void usesExactPromptJsonDataAndOutputsNamesAndRewrite() throws Exception {
        List<JsonNode> requests = new ArrayList<>();
        HttpServer server = server(exchange -> {
            requests.add(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            respond(exchange, "{\"needRetrieval\":true,\"processNames\":[\"采购订单\"],"
                    + "\"operationNames\":[\"修改采购订单\"],\"rewrittenQuery\":\"修改采购订单草稿中的商品数量\"}");
        });
        try {
            var rewriter = new ProcessQueryRewriter(properties(server.getAddress().getPort(), 1500, 10240,
                    1500), MAPPER);
            var decision = rewriter.rewrite("把刚才那个数量改成100", List.of(
                    new ConversationTurn("帮我创建一张采购订单。", "已创建采购订单草稿。")), false);
            assertThat(decision.needRetrieval()).isTrue();
            assertThat(decision.rewrittenQuery()).isEqualTo("修改采购订单草稿中的商品数量");
            assertThat(decision.processNames()).containsExactly("采购订单");
            assertThat(decision.operationNames()).containsExactly("修改采购订单");
            assertThat(decision.degraded()).isFalse();
            assertThat(ProcessQueryPrompt.SYSTEM_PROMPT).contains("不得将销售退货擅自改为采购退货", "只输出合法 JSON");
            assertThat(ProcessQueryPrompt.snapshotSha256())
                    .isEqualTo("9f4311557182a4b155fb40fac1f3ecb27d88ab1115d926bb13466cad8fd56a56");
            assertThat(requests).hasSize(1);
            JsonNode request = requests.getFirst();
            assertThat(request.get("system").asText()).isEqualTo(ProcessQueryPrompt.SYSTEM_PROMPT);
            assertThat(request.get("model").asText()).isEqualTo("qwen3.5:2b-erp-10k");
            assertThat(request.get("stream").asBoolean()).isFalse();
            assertThat(request.get("think").asBoolean()).isFalse();
            assertThat(request.get("format").get("additionalProperties").asBoolean()).isFalse();
            assertThat(request.get("options").get("temperature").asDouble()).isZero();
            assertThat(request.get("options").get("num_ctx").asInt()).isEqualTo(10240);
            assertThat(request.get("options").get("num_predict").asInt()).isEqualTo(512);
            String data = request.get("prompt").asText();
            assertThat(data).contains("【近期对话】", "用户：帮我创建一张采购订单。", "助手：已创建采购订单草稿。",
                    "【当前用户问题】", "把刚才那个数量改成100");
            assertThat(request.get("system").asText()).doesNotContain("把刚才那个数量改成100");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void skipsFalseAndFormatOnlyButFallsBackOnProtocolErrorsAndForceMismatch() throws Exception {
        Queue<String> responses = new ConcurrentLinkedQueue<>();
        HttpServer server = server(exchange -> {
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
            int port = server.getAddress().getPort();
            var rewriter = new ProcessQueryRewriter(properties(port, 1500, 10240, 1500), MAPPER);
            responses.add("{\"needRetrieval\":false,\"processNames\":[],\"operationNames\":[],"
                    + "\"rewrittenQuery\":null}");
            var skip = rewriter.rewrite("查昨天销售额", List.of(), false);
            assertThat(skip.needRetrieval()).isFalse();
            assertThat(skip.rewrittenQuery()).isNull();

            responses.add("{\"needRetrieval\":false,\"processNames\":[],\"operationNames\":[],"
                    + "\"rewrittenQuery\":null}");
            var forced = rewriter.rewrite("查昨天销售额", List.of(), true);
            assertThat(forced.needRetrieval()).isTrue();
            assertThat(forced.rewrittenQuery()).isEqualTo("查昨天销售额");
            assertThat(forced.degraded()).isTrue();

            List<String> anomalies = List.of(
                    "{\"needRetrieval\":true,\"processNames\":[],\"operationNames\":[],\"rewrittenQuery\":null}",
                    "{\"needRetrieval\":false,\"processNames\":[],\"operationNames\":[],\"rewrittenQuery\":\"不应有\"}",
                    "{\"needRetrieval\":true,\"processNames\":[],\"operationNames\":[]}",
                    "{\"needRetrieval\":true,\"processNames\":\"采购订单\",\"operationNames\":[],\"rewrittenQuery\":\"x\"}",
                    "{\"needRetrieval\":true,\"processNames\":[],\"operationNames\":[],\"rewrittenQuery\":\"x\",\"extra\":1}",
                    "{\"needRetrieval\":true,\"processNames\":[],\"operationNames\":[],\"rewrittenQuery\":\"x\"} 解释",
                    "{\"needRetrieval\":\"true\",\"processNames\":[],\"operationNames\":[],\"rewrittenQuery\":\"x\"}",
                    "HTTP500",
                    "not json");
            for (String anomaly : anomalies) {
                responses.add(anomaly);
                var decision = rewriter.rewrite("采购订单怎么取消", List.of(), false);
                assertThat(decision.needRetrieval()).isTrue();
                assertThat(decision.rewrittenQuery()).isEqualTo("采购订单怎么取消");
                assertThat(decision.degraded()).isTrue();
            }
        } finally {
            server.stop(0);
        }
    }

    @Test
    void appliesHistoryTurnsBudgetAndContextDegradeAndFormatSkipWithoutCallingModel() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        List<JsonNode> requests = new ArrayList<>();
        HttpServer server = server(exchange -> {
            calls.incrementAndGet();
            requests.add(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            respond(exchange, "{\"needRetrieval\":false,\"processNames\":[],\"operationNames\":[],"
                    + "\"rewrittenQuery\":null}");
        });
        try {
            int port = server.getAddress().getPort();
            var rewriter = new ProcessQueryRewriter(properties(port, 1500, 10240, 1500), MAPPER);
            assertThat(rewriter.rewrite("改成两句话", List.of(new ConversationTurn("查昨天销售额", "十件")),
                    false).needRetrieval()).isFalse();
            assertThat(calls.get()).isZero();

            // 历史最多前 2 轮
            List<ConversationTurn> turns = List.of(
                    new ConversationTurn("旧一", "答一"), new ConversationTurn("旧二", "答二"),
                    new ConversationTurn("旧三", "答三"));
            rewriter.rewrite("当前问题", turns, false);
            String first = requests.get(0).get("prompt").asText();
            assertThat(first).contains("用户：旧二", "用户：旧三").doesNotContain("用户：旧一");
            assertThat(first.indexOf("用户：旧二")).isLessThan(first.indexOf("用户：旧三"));

            // 历史 Token 预算按完整轮丢弃最旧
            var tight = new ProcessQueryRewriter(properties(port, 15, 10240, 1500), MAPPER);
            tight.rewrite("当前问题", turns, false);
            String tightData = requests.get(1).get("prompt").asText();
            assertThat(tightData).contains("用户：旧三").doesNotContain("用户：旧一", "用户：旧二");

            // 模型窗口不足：2 轮 -> 1 轮 -> 0 轮，当前问题仍保留
            var small = new ProcessQueryRewriter(properties(port, 10000, 8192, 1500), MAPPER);
            List<ConversationTurn> longTurns = List.of(
                    new ConversationTurn("旧一".repeat(700), "答一".repeat(700)),
                    new ConversationTurn("旧二".repeat(700), "答二".repeat(700)));
            small.rewrite("当前问题", longTurns, false);
            String degraded = requests.get(2).get("prompt").asText();
            assertThat(degraded).contains("旧二").doesNotContain("旧一").contains("当前问题");

            List<ConversationTurn> hugeTurns = List.of(
                    new ConversationTurn("旧一".repeat(2000), "答一".repeat(2000)),
                    new ConversationTurn("旧二".repeat(2000), "答二".repeat(2000)));
            small.rewrite("当前问题", hugeTurns, false);
            String zero = requests.get(3).get("prompt").asText();
            assertThat(zero).doesNotContain("【近期对话】").contains("【当前用户问题】", "当前问题");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void expiredOverallBudgetFallsBackToRawQuestionWithoutCallingModel() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        HttpServer server = server(exchange -> {
            calls.incrementAndGet();
            respond(exchange, "{\"needRetrieval\":false,\"processNames\":[],\"operationNames\":[],"
                    + "\"rewrittenQuery\":null}");
        });
        try {
            var rewriter = new ProcessQueryRewriter(properties(server.getAddress().getPort(), 1500, 10240,
                    1500), MAPPER);
            ProcessPrepareDeadline deadline = ProcessPrepareDeadline.start(1);
            long spinUntil = System.nanoTime() + 5_000_000L;
            while (System.nanoTime() < spinUntil) {
                // 等待 1ms 预算耗尽
            }
            var decision = rewriter.rewrite("采购订单怎么取消", List.of(), false, deadline);

            assertThat(decision.degraded()).isTrue();
            assertThat(decision.needRetrieval()).isTrue();
            assertThat(decision.rewrittenQuery()).isEqualTo("采购订单怎么取消");
            assertThat(calls.get()).isZero();
        } finally {
            server.stop(0);
        }
    }

    private interface Handler {
        void handle(HttpExchange exchange) throws IOException;
    }
}
