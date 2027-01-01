package com.qiheng.erp.ai.capability.knowledge.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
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

class DomainRerankServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AiDomainKnowledgeProperties properties(int port, int inputBudget, int candidateLimit) {
        return new AiDomainKnowledgeProperties(true, "ai_domain_knowledge",
                new AiDomainKnowledgeProperties.Embedding("qwen3-embedding:0.6b", 1024, 8,
                        "http://127.0.0.1:" + port, 5000),
                new AiDomainKnowledgeProperties.Chunking("domain-v1", 2000, 512, 64, 2),
                new AiDomainKnowledgeProperties.Query(2, 1500),
                new AiDomainKnowledgeProperties.Retrieval(15, 100, 5000),
                new AiDomainKnowledgeProperties.Fusion(5, 0.2, 0.3, 0.2, 0.3, 0.4, 0.60, 5),
                new AiDomainKnowledgeProperties.Llm("qwen3.5:2b-erp-10k", 10240, false, 0,
                        "http://127.0.0.1:" + port, 5000, 1024),
                new AiDomainKnowledgeProperties.Rerank(candidateLimit, inputBudget, 1024, 716, 1),
                new AiDomainKnowledgeProperties.Parent(0.70, 400),
                new AiDomainKnowledgeProperties.Context(17000, 2000, 6000),
                new AiDomainKnowledgeProperties.Sync(300));
    }

    @Test
    void scoresCandidatesWithArrayProtocolWithoutReordering() throws Exception {
        List<JsonNode> requests = new ArrayList<>();
        HttpServer server = server(exchange -> {
            requests.add(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            respond(exchange, "{\"scores\":[{\"id\":301,\"score\":1.0},{\"id\":302,\"score\":0.05}]}");
        });
        try {
            var service = new DomainRerankService(properties(server.getAddress().getPort(), 8500, 15), MAPPER);
            var result = service.score("退给供货商的货为什么不能再卖？", "采购退货审核后的库存预占如何影响可用库存？",
                    List.of(new DomainRerankCandidate(301, "采购退货审核后，待退给供应商的货物会预占仓库库存。"),
                            new DomainRerankCandidate(302, "客户销售退货在确认入库后增加账面库存。")));
            assertThat(result.allFailed()).isFalse();
            assertThat(result.scores()).containsEntry(301L, 1.0).containsEntry(302L, 0.05);
            assertThat(result.batches()).hasSize(1);
            JsonNode request = requests.getFirst();
            assertThat(request.get("system").asText()).isEqualTo(DomainRerankPrompt.SYSTEM_PROMPT);
            assertThat(request.get("format").get("properties").get("scores").get("type").asText()).isEqualTo("array");
            assertThat(request.get("options").get("num_ctx").asInt()).isEqualTo(10240);
            assertThat(request.get("options").get("num_predict").asInt()).isEqualTo(1024);
            assertThat(request.get("think").asBoolean()).isFalse();
            assertThat(request.get("stream").asBoolean()).isFalse();
            JsonNode data = MAPPER.readTree(request.get("prompt").asText());
            assertThat(data.get("question").asText()).isEqualTo("退给供货商的货为什么不能再卖？");
            assertThat(data.get("candidates").get(0).get("id").asInt()).isEqualTo(301);
            assertThat(data.get("rewrittenQuery").asText()).isNotBlank();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsInvalidScoresWithRetryAndKeepsPartialSuccessAcrossBatches() throws Exception {
        AtomicInteger calls = new AtomicInteger();
        Queue<String> responses = new ConcurrentLinkedQueue<>();
        HttpServer server = server(exchange -> {
            calls.incrementAndGet();
            String next = responses.poll();
            respond(exchange, next == null ? "{\"scores\":[]}" : next);
        });
        try {
            int port = server.getAddress().getPort();
            var service = new DomainRerankService(properties(port, 8500, 15), MAPPER);
            List<DomainRerankCandidate> two = List.of(new DomainRerankCandidate(1, "正文一"),
                    new DomainRerankCandidate(2, "正文二"));
            // 第一次非法，按配置重试一次后成功
            responses.add("{\"scores\":[{\"id\":2,\"score\":0.3},{\"id\":1,\"score\":0.3}]}");
            responses.add("{\"scores\":[{\"id\":1,\"score\":0.3},{\"id\":2,\"score\":0.8}]}");
            var retried = service.score("问题", null, two);
            assertThat(retried.allFailed()).isFalse();
            assertThat(retried.scores()).containsEntry(1L, 0.3).containsEntry(2L, 0.8);
            assertThat(calls.get()).isEqualTo(2);

            List<String> invalid = List.of(
                    "{\"scores\":[{\"id\":1,\"score\":0.9},{\"id\":2,\"score\":0.6}]}",
                    "{\"scores\":[{\"id\":1,\"score\":0.3},{\"id\":1,\"score\":0.6}]}",
                    "{\"scores\":[{\"id\":1,\"score\":\"0.3\"},{\"id\":2,\"score\":0.6}]}",
                    "{\"scores\":[{\"id\":1,\"score\":1.5},{\"id\":2,\"score\":0.6}]}",
                    "{\"scores\":[{\"id\":1,\"score\":0.3,\"reason\":\"x\"},{\"id\":2,\"score\":0.6}]}",
                    "{\"scores\":[{\"id\":1,\"score\":0.3},{\"id\":2,\"score\":0.6}],\"other\":1}",
                    "{\"scores\":[{\"id\":1,\"score\":0.3},{\"id\":2,\"score\":0.6}]} trailing");
            for (String response : invalid) {
                responses.add(response);
                responses.add(response);
                var failed = service.score("问题", null, two);
                assertThat(failed.allFailed()).isTrue();
                assertThat(failed.scores()).isEmpty();
                assertThat(failed.failedIds()).containsExactlyInAnyOrder(1L, 2L);
                assertThat(failed.batches()).allMatch(batch -> !batch.success());
            }

            // 小预算强制分两批；第一批成功，第二批失败 -> 成功批保留，缺分不当作满分
            responses.add("{\"scores\":[{\"id\":1,\"score\":0.8}]}");
            responses.add("not json");
            responses.add("not json");
            var smallBudget = new DomainRerankService(properties(port, 1100, 15), MAPPER);
            var partial = smallBudget.score("问题", "改写", List.of(
                    new DomainRerankCandidate(1, "正文一".repeat(1)),
                    new DomainRerankCandidate(2, "正文二".repeat(300))));
            assertThat(partial.batches().size()).isGreaterThanOrEqualTo(2);
            assertThat(partial.scores()).containsEntry(1L, 0.8);
            assertThat(partial.failedIds()).contains(2L);
            assertThat(partial.partialFailure()).isTrue();
            assertThat(partial.allFailed()).isFalse();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void singleOversizedCandidateIsExplicitlyFailedNotScoredAsFull() throws Exception {
        HttpServer server = server(exchange -> respond(exchange, "{\"scores\":[{\"id\":9,\"score\":0.8}]}"));
        try {
            var service = new DomainRerankService(properties(server.getAddress().getPort(), 50, 15), MAPPER);
            var result = service.score("问题", "改写内容", List.of(new DomainRerankCandidate(9, "很长的候选".repeat(100))));
            assertThat(result.allFailed()).isTrue();
            assertThat(result.scores()).isEmpty();
            assertThat(result.failedIds()).containsExactly(9L);
            assertThat(result.batches().getFirst().error()).isEqualTo("INPUT_OVER_BUDGET");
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

    private static void respond(HttpExchange exchange, String responseText) throws IOException {
        send(exchange, 200, MAPPER.writeValueAsString(java.util.Map.of("response", responseText)));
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

    @Test
    void onlyMissingScoresAreRetriedAndGoodScoresSurvive() throws Exception {
        List<JsonNode> requests = new ArrayList<>();
        HttpServer server = server(exchange -> {
            JsonNode request = MAPPER.readTree(exchange.getRequestBody().readAllBytes());
            requests.add(MAPPER.readTree(request.get("prompt").asText()).get("candidates"));
            respond(exchange, requests.size() % 2 == 1
                    ? "{\"scores\":[{\"id\":1,\"score\":1.0},{\"id\":3,\"score\":0.8}]}"
                    : requests.size() == 2 ? "{\"scores\":[{\"id\":2,\"score\":0.3}]}" : "{\"scores\":[]}");
        });
        try {
            var service = new DomainRerankService(properties(server.getAddress().getPort(), 8500, 15), MAPPER);
            var items = List.of(new DomainRerankCandidate(1, "甲"), new DomainRerankCandidate(2, "乙"),
                    new DomainRerankCandidate(3, "丙"));
            var ok = service.score("查询", null, items);
            assertThat(ok.scores()).hasSize(3).containsEntry(2L, 0.3);
            assertThat(requests.get(1)).hasSize(1);
            assertThat(requests.get(1).get(0).get("id").asLong()).isEqualTo(2);
            var partial = service.score("查询", null, items);
            assertThat(partial.partialFailure()).isTrue();
            assertThat(partial.failedIds()).containsExactly(2L);
            assertThat(partial.scores()).containsOnlyKeys(1L, 3L);
        } finally {
            server.stop(0);
        }
    }
}
