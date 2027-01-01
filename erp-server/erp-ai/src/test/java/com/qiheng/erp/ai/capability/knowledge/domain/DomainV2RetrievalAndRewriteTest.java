package com.qiheng.erp.ai.capability.knowledge.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.search.SearchService;
import com.qiheng.erp.search.domain.EmbeddingService;
import com.qiheng.erp.search.domain.VectorSearchService;
import com.qiheng.erp.search.model.MultiSearchResult;
import com.qiheng.erp.search.model.SearchHit;
import com.qiheng.erp.search.model.SearchResult;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedQueue;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** S04、S10、S11 检索融合/阈值与改写降级补充场景。 */
class DomainV2RetrievalAndRewriteTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AiDomainKnowledgeProperties properties(AiDomainKnowledgeProperties.Fusion fusion) {
        return new AiDomainKnowledgeProperties(true, "ai_domain_knowledge",
                new AiDomainKnowledgeProperties.Embedding("qwen3-embedding:0.6b", 1024, 8,
                        "http://127.0.0.1:11434", 5000),
                new AiDomainKnowledgeProperties.Chunking("domain-v1", 2000, 512, 64, 2),
                new AiDomainKnowledgeProperties.Query(2, 1500),
                new AiDomainKnowledgeProperties.Retrieval(15, 100, 5000), fusion,
                new AiDomainKnowledgeProperties.Llm("qwen3.5:2b-erp-10k", 10240, false, 0,
                        "http://127.0.0.1:11434", 5000, 1024),
                new AiDomainKnowledgeProperties.Rerank(15, 8500, 1024, 716, 1),
                new AiDomainKnowledgeProperties.Parent(0.70, 400),
                new AiDomainKnowledgeProperties.Context(17000, 2000, 6000),
                new AiDomainKnowledgeProperties.Sync(300));
    }

    private AiDomainKnowledgeProperties rewriterProperties(int port, int inputBudget, int historyTokens) {
        return new AiDomainKnowledgeProperties(true, "ai_domain_knowledge",
                new AiDomainKnowledgeProperties.Embedding("qwen3-embedding:0.6b", 1024, 8,
                        "http://127.0.0.1:" + port, 5000),
                new AiDomainKnowledgeProperties.Chunking("domain-v1", 2000, 512, 64, 2),
                new AiDomainKnowledgeProperties.Query(2, historyTokens),
                new AiDomainKnowledgeProperties.Retrieval(15, 100, 5000),
                new AiDomainKnowledgeProperties.Fusion(5, 0.2, 0.3, 0.2, 0.3, 0.4, 0.60, 5),
                new AiDomainKnowledgeProperties.Llm("qwen3.5:2b-erp-10k", 10240, false, 0,
                        "http://127.0.0.1:" + port, 150, 512),
                new AiDomainKnowledgeProperties.Rerank(15, inputBudget, 1024, 716, 1),
                new AiDomainKnowledgeProperties.Parent(0.70, 400),
                new AiDomainKnowledgeProperties.Context(17000, 2000, 6000),
                new AiDomainKnowledgeProperties.Sync(300));
    }

    private Map<String, Object> doc(long chunkId, long documentId, Long parentId, String content) {
        Map<String, Object> map = new LinkedHashMap<>();
        map.put("chunkId", chunkId);
        map.put("documentId", documentId);
        map.put("parentId", parentId);
        map.put("content", content);
        map.put("contentHash", com.qiheng.erp.search.domain.KnowledgeTextUtils.sha256(content));
        map.put("domain", "warehouse");
        map.put("status", 1);
        map.put("embeddingModel", "qwen3-embedding:0.6b");
        return map;
    }

    @SafeVarargs
    private SearchResult<Map> result(long took, Object... rankAndDocs) {
        List<SearchHit<Map>> hits = new ArrayList<>();
        for (int index = 0; index < rankAndDocs.length; index += 2) {
            long id = ((Number) rankAndDocs[index]).longValue();
            @SuppressWarnings("unchecked")
            Map<String, Object> source = (Map<String, Object>) rankAndDocs[index + 1];
            hits.add(new SearchHit<>(String.valueOf(id), 1.0, index / 2 + 1, source));
        }
        return new SearchResult<>(took, (long) hits.size(), "eq", hits);
    }

    private MultiSearchResult<Map> multi(MultiSearchResult.Route<Map>... routes) {
        return new MultiSearchResult<>(5L, List.of(routes));
    }

    private MultiSearchResult.Route<Map> route(int index, SearchResult<Map> result, String error) {
        return new MultiSearchResult.Route<>(index, result, error);
    }

    private EmbeddingService embeddings() {
        return new EmbeddingService() {
            @Override
            public String model() {
                return "qwen3-embedding:0.6b";
            }

            @Override
            public int dimensions() {
                return 4;
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                List<float[]> vectors = new ArrayList<>();
                for (String ignored : texts) {
                    vectors.add(new float[]{1, 0, 0, 0});
                }
                return vectors;
            }
        };
    }

    @Test
    void s04VisibleParentAndChunkOccupyTopTwoWithoutBackfill() {
        var properties = properties(new AiDomainKnowledgeProperties.Fusion(5, 0.2, 0.3, 0.2, 0.3, 0.4, 0.60, 2));
        SearchService search = mock(SearchService.class);
        VectorSearchService vectors = mock(VectorSearchService.class);
        DomainRerankService rerank = mock(DomainRerankService.class);
        Map<String, Object> childP = doc(301, 1, 201L, "父块P的子块正文");
        Map<String, Object> independentX = doc(501, 2, null, "独立块X正文");
        Map<String, Object> newY = doc(601, 3, null, "新块Y正文");
        when(search.multiSearch(anyList(), any(), eq(Map.class))).thenReturn(multi(
                route(0, result(2, 301L, childP, 501L, independentX, 601L, newY), null),
                route(1, result(2, 301L, childP, 501L, independentX, 601L, newY), null)));
        when(vectors.vectorSearch(any(), any(), eq(Map.class)))
                .thenReturn(result(3, 301L, childP, 501L, independentX, 601L, newY))
                .thenReturn(result(3, 301L, childP, 501L, independentX, 601L, newY));
        @SuppressWarnings("unchecked")
        ArgumentCaptor<List<DomainRerankCandidate>> captured = ArgumentCaptor.forClass(List.class);
        when(rerank.score(anyString(), any(), captured.capture(), any(Duration.class))).thenReturn(
                new DomainRerankResult(Map.of(301L, 1.0, 501L, 1.0, 601L, 0.95), List.of(), List.of(), List.of(), false, false,
                        "qwen3.5:2b-erp-10k", 10));
        var service = new DomainRetrievalService(properties, search, vectors, embeddings(), rerank);
        DomainQueryDecision decision = DomainQueryDecision.retrieve("改写查询", false, null,
                "qwen3.5:2b-erp-10k", 5);
        // 已展示完整父块 P=201 和独立块 X=501；子块 301 经父块判定为重命中。
        var outcome = service.retrieve(decision, "原始问题", "user_turn", Set.of(201L, 501L), 1, 2);
        assertThat(outcome.passedIds()).isEmpty();
        assertThat(outcome.rehitIds()).containsExactlyInAnyOrder(301L, 501L);
        assertThat(captured.getValue()).extracting(DomainRerankCandidate::id).containsExactly(301L, 501L, 601L);
        assertThat(outcome.trace().candidates()).extracting(DomainRetrievalTrace.CandidateTrace::id)
                .containsExactly(301L, 501L, 601L);
        assertThat(outcome.trace().candidates()).extracting(DomainRetrievalTrace.CandidateTrace::id)
                .doesNotHaveDuplicates();
    }

    @Test
    void s10RewriteTimeoutFallsBackToOriginalAndHistoryDegradesTwoToOneToZero() throws Exception {
        Queue<String> responses = new ConcurrentLinkedQueue<>();
        List<JsonNode> requests = new ArrayList<>();
        HttpServer server = server(exchange -> {
            requests.add(MAPPER.readTree(exchange.getRequestBody().readAllBytes()));
            String next = responses.poll();
            if (next == null) {
                Thread.sleep(700);
                respond(exchange, "{\"needRetrieval\":true,\"rewrittenQuery\":\"迟到\"}");
            } else {
                respond(exchange, next);
            }
        });
        try {
            int port = server.getAddress().getPort();
            var rewriter = new DomainQueryRewriter(rewriterProperties(port, 100, 100000), MAPPER);
            var timeoutDecision = rewriter.rewrite("原问题内容", List.of(), false);
            assertThat(timeoutDecision.needRetrieval()).isTrue();
            assertThat(timeoutDecision.rewrittenQuery()).isEqualTo("原问题内容");
            assertThat(timeoutDecision.degraded()).isTrue();
            assertThat(timeoutDecision.error()).isNotBlank();
            assertThat(timeoutDecision.elapsedMillis()).isLessThan(1500);
            Thread.sleep(800);

            // 两轮历史超过 2B 窗口：先降为 1 轮，仍超限再降为 0 轮。
            responses.add("{\"needRetrieval\":false,\"rewrittenQuery\":null}");
            responses.add("{\"needRetrieval\":false,\"rewrittenQuery\":null}");
            var oneTurnLeft = rewriter.rewrite("当前问题",
                    List.of(new com.qiheng.erp.ai.capability.knowledge.common.model.ConversationTurn(
                                    "旧".repeat(2500), "答".repeat(2500)),
                            new com.qiheng.erp.ai.capability.knowledge.common.model.ConversationTurn(
                                    "旧二".repeat(1250), "答二".repeat(1250))), false);
            assertThat(oneTurnLeft.degraded()).isFalse();
            JsonNode first = MAPPER.readTree(requests.get(1).get("prompt").asText());
            assertThat(first.get("history")).hasSize(1);
            var zeroTurnsLeft = rewriter.rewrite("当前问题",
                    List.of(new com.qiheng.erp.ai.capability.knowledge.common.model.ConversationTurn(
                                    "旧".repeat(4000), "答".repeat(4000)),
                            new com.qiheng.erp.ai.capability.knowledge.common.model.ConversationTurn(
                                    "旧二".repeat(2000), "答二".repeat(2000))), false);
            assertThat(zeroTurnsLeft.degraded()).isFalse();
            JsonNode second = MAPPER.readTree(requests.get(2).get("prompt").asText());
            assertThat(second.get("history")).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void s11ThresholdExactBoundaryPassesAndBelowFails() {
        var properties = properties(new AiDomainKnowledgeProperties.Fusion(5, 1.0, 0.0, 0.0, 0.0, 0.5, 0.75, 5));
        Map<String, Object> candidate = doc(501, 1, null, "边界正文");
        for (double modelScore : new double[]{0.5, 0.4999}) {
            SearchService search = mock(SearchService.class);
            VectorSearchService vectors = mock(VectorSearchService.class);
            DomainRerankService rerank = mock(DomainRerankService.class);
            when(search.multiSearch(anyList(), any(), eq(Map.class))).thenReturn(
                    multi(route(0, result(2, 501L, candidate), null)));
            when(vectors.vectorSearch(any(), any(), eq(Map.class))).thenReturn(result(1));
            when(rerank.score(anyString(), any(), anyList(), any(Duration.class))).thenReturn(
                    new DomainRerankResult(Map.of(501L, modelScore), List.of(), List.of(), List.of(), false, false,
                            "m", 1));
            var service = new DomainRetrievalService(properties, search, vectors, embeddings(), rerank);
            DomainQueryDecision decision = DomainQueryDecision.retrieve("同问题", false, null, "m", 1);
            var outcome = service.retrieve(decision, "同问题", "user_turn", Set.of(), 0, 0);
            var scoreTrace = outcome.trace().scores().getFirst();
            assertThat(scoreTrace.retrievalScore()).isCloseTo(1.0, org.assertj.core.data.Offset.offset(1e-9));
            if (modelScore == 0.5) {
                assertThat(scoreTrace.finalScore()).isEqualTo(0.75);
                assertThat(scoreTrace.passed()).isTrue();
                assertThat(outcome.passedIds()).containsExactly(501L);
            } else {
                assertThat(scoreTrace.finalScore()).isLessThan(0.75);
                assertThat(scoreTrace.passed()).isFalse();
                assertThat(scoreTrace.reason()).isEqualTo("BELOW_THRESHOLD");
                assertThat(outcome.passedIds()).isEmpty();
            }
        }
    }

    private HttpServer server(Handler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/generate", exchange -> {
            try {
                handler.handle(exchange);
            } catch (RuntimeException error) {
                send(exchange, 500, "{\"error\":\"test\"}");
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    private static void respond(HttpExchange exchange, String responseText) throws IOException {
        send(exchange, 200, MAPPER.writeValueAsString(Map.of("response", responseText)));
    }

    private static void send(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }

    private interface Handler {
        void handle(HttpExchange exchange) throws IOException, InterruptedException;
    }
}
