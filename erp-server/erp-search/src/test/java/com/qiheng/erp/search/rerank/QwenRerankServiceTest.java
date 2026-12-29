package com.qiheng.erp.search.rerank;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.search.config.RerankProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class QwenRerankServiceTest {

    private HttpServer server;
    private String responseBody = "{}";
    private int status = 200;

    @AfterEach
    void tearDown() {
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void mapsScoresByResponseIndexNotResultOrder() throws Exception {
        responseBody = "{\"model\":\"rerank-test\",\"results\":[{\"index\":1,\"relevance_score\":0.12},"
                + "{\"index\":0,\"relevance_score\":0.91}]}";
        QwenRerankService service = service();
        RerankResult result = service.rerank(RerankRequest.builder()
                .query("哪些商品库存积压")
                .candidates(List.of(new RerankCandidate("101", "库存周转率"), new RerankCandidate("102", "库存金额")))
                .build());
        assertThat(result.model()).isEqualTo("rerank-test");
        assertThat(result.scores()).extracting(RerankResult.RerankScore::id).containsExactly("101", "102");
        assertThat(result.scores().getFirst().score()).isEqualTo(0.91);
        assertThat(result.scores().get(1).score()).isEqualTo(0.12);
    }

    @Test
    void rejectsMissingDuplicateOutOfRangeAndInvalidScores() throws Exception {
        List<String> invalidBodies = List.of(
                "{\"results\":[{\"index\":0,\"relevance_score\":0.5}]}",
                "{\"results\":[{\"index\":0,\"relevance_score\":0.5},{\"index\":0,\"relevance_score\":0.6}]}",
                "{\"results\":[{\"index\":0,\"relevance_score\":0.5},{\"index\":2,\"relevance_score\":0.6}]}",
                "{\"results\":[{\"index\":0,\"relevance_score\":1.01},{\"index\":1,\"relevance_score\":0.6}]}",
                "{\"results\":[{\"index\":0,\"relevance_score\":-0.01},{\"index\":1,\"relevance_score\":0.6}]}");
        RerankRequest request = RerankRequest.builder().query("问题")
                .candidates(List.of(new RerankCandidate("1", "甲"), new RerankCandidate("2", "乙"))).build();
        for (String body : invalidBodies) {
            responseBody = body;
            assertThatThrownBy(() -> service().rerank(request)).isInstanceOf(RerankException.class);
        }
    }

    @Test
    void reportsHttpFailureAsRerankException() throws Exception {
        status = 503;
        responseBody = "unavailable";
        RerankRequest request = RerankRequest.builder().query("问题")
                .candidates(List.of(new RerankCandidate("1", "甲"))).build();
        assertThatThrownBy(() -> service().rerank(request))
                .isInstanceOf(RerankException.class).hasMessageContaining("503");
    }

    @Test
    void sendsQueryDocumentsTopNWithoutSensitiveData() throws Exception {
        final String[] captured = new String[1];
        responseBody = "{\"results\":[{\"index\":0,\"relevance_score\":0.7}]}";
        startServer(captured);
        RerankRequest request = RerankRequest.builder().query("问题")
                .candidates(List.of(new RerankCandidate("1", "甲"))).build();
        service().rerank(request);
        JsonNode body = new ObjectMapper().readTree(captured[0]);
        assertThat(body.path("query").asText()).isEqualTo("问题");
        assertThat(body.path("documents").get(0).asText()).isEqualTo("甲");
        assertThat(body.path("top_n").asInt()).isEqualTo(1);
        assertThat(body.has("model")).isFalse();
    }

    @Test
    void rejectsMalformedNonFiniteAndInvalidIndexResponses() throws Exception {
        List<String> invalidBodies = List.of(
                "not-json",
                "{\"results\":{}}",
                "{\"results\":[{\"index\":0,\"relevance_score\":null},{\"index\":1,\"relevance_score\":0.6}]}",
                "{\"results\":[{\"index\":0,\"relevance_score\":\"0.5\"},{\"index\":1,\"relevance_score\":0.6}]}",
                "{\"results\":[{\"index\":0,\"relevance_score\":1e400},{\"index\":1,\"relevance_score\":0.6}]}",
                "{\"results\":[{\"index\":0.0,\"relevance_score\":0.5},{\"index\":1,\"relevance_score\":0.6}]}",
                "{\"results\":[{\"index\":\"0\",\"relevance_score\":0.5},{\"index\":1,\"relevance_score\":0.6}]}",
                "{\"results\":[{\"index\":-1,\"relevance_score\":0.5},{\"index\":1,\"relevance_score\":0.6}]}",
                "{\"results\":[{\"index\":4294967296,\"relevance_score\":0.5},{\"index\":1,\"relevance_score\":0.6}]}",
                "{\"results\":[\"bad\",{\"index\":1,\"relevance_score\":0.6}]}");
        RerankRequest request = RerankRequest.builder().query("问题")
                .candidates(List.of(new RerankCandidate("1", "甲"), new RerankCandidate("2", "乙"))).build();
        for (String body : invalidBodies) {
            responseBody = body;
            assertThatThrownBy(() -> service().rerank(request))
                    .as("响应应被拒绝：%s", body)
                    .isInstanceOf(RerankException.class);
        }
    }

    @Test
    void acceptsBoundaryScoresAndRejectsInvalidRequestsBeforeHttp() throws Exception {
        responseBody = "{\"results\":[{\"index\":1,\"relevance_score\":1.0},"
                + "{\"index\":0,\"relevance_score\":0.0}]}";
        RerankResult result = service().rerank(RerankRequest.builder().query("问题")
                .candidates(List.of(new RerankCandidate("1", "甲"), new RerankCandidate("2", "乙"))).build());
        assertThat(result.scores()).extracting(RerankResult.RerankScore::id).containsExactly("1", "2");
        assertThat(result.scores()).extracting(RerankResult.RerankScore::score).containsExactly(0.0, 1.0);

        QwenRerankService offline = new QwenRerankService(
                new RerankProperties("http://127.0.0.1:1/v1/rerank", null, 100, 100), new ObjectMapper());
        assertThatThrownBy(() -> offline.rerank(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> offline.rerank(RerankRequest.builder().query("  ").candidate(
                new RerankCandidate("1", "甲")).build())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> offline.rerank(RerankRequest.builder().query("问题").build()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> offline.rerank(RerankRequest.builder().query("问题")
                .candidates(List.of(new RerankCandidate("1", "甲"), new RerankCandidate("1", "乙"))).build()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("重复");
        assertThatThrownBy(() -> offline.rerank(RerankRequest.builder().query("问题")
                .candidate(new RerankCandidate(" ", "甲")).build()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> offline.rerank(RerankRequest.builder().query("问题")
                .candidate(new RerankCandidate("1", " ")).build()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> offline.rerank(RerankRequest.builder().query("问题")
                .candidate(new RerankCandidate("1", "甲")).build()))
                .isInstanceOf(RerankException.class);
    }

    @Test
    void trimsQueryUsesConfiguredOrRequestModelAndKeepsDocumentOrder() throws Exception {
        final String[] captured = new String[1];
        responseBody = "{\"results\":[{\"index\":0,\"relevance_score\":0.7},"
                + "{\"index\":1,\"relevance_score\":0.3}]}";
        startServer(captured);
        String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/rerank";
        QwenRerankService service = new QwenRerankService(
                new RerankProperties(url, "prop-model", 1000, 3000), new ObjectMapper());
        RerankRequest base = RerankRequest.builder().query("  哪些库存积压  ")
                .candidate(new RerankCandidate("101", "库存周转率"))
                .candidate(new RerankCandidate("102", "库存金额")).build();
        service.rerank(base);
        JsonNode body = new ObjectMapper().readTree(captured[0]);
        assertThat(body.path("query").asText()).isEqualTo("哪些库存积压");
        assertThat(body.path("documents")).hasSize(2);
        assertThat(body.path("documents").get(0).asText()).isEqualTo("库存周转率");
        assertThat(body.path("documents").get(1).asText()).isEqualTo("库存金额");
        assertThat(body.path("top_n").asInt()).isEqualTo(2);
        assertThat(body.path("model").asText()).isEqualTo("prop-model");

        service.rerank(RerankRequest.builder().query("问题")
                .candidate(new RerankCandidate("101", "库存周转率"))
                .candidate(new RerankCandidate("102", "库存金额"))
                .model("  override-model  ").build());
        JsonNode overridden = new ObjectMapper().readTree(captured[0]);
        assertThat(overridden.path("model").asText()).isEqualTo("override-model");
    }

    private QwenRerankService service() throws IOException {
        if (server == null) {
            startServer(new String[1]);
        }
        RerankProperties properties = new RerankProperties(
                "http://127.0.0.1:" + server.getAddress().getPort() + "/v1/rerank",
                null, 1000, 3000);
        return new QwenRerankService(properties, new ObjectMapper());
    }

    private void startServer(String[] captured) throws IOException {
        if (server != null) {
            server.stop(0);
        }
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/v1/rerank", exchange -> {
            captured[0] = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] bytes = responseBody.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
    }
}
