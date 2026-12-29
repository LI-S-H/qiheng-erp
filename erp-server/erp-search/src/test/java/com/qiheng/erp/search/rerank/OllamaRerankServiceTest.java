package com.qiheng.erp.search.rerank;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OllamaRerankServiceTest {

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
    void formatsPromptOnlyWhenExplicitlyEnabled() throws Exception {
        String[] captured = new String[1];
        responseBody = envelope("{\"scores\":{\"1\":0.8}}", "qwen3.5:2b");
        startServer(captured);
        service("可信评分指令").rerank(request());
        String compact = new ObjectMapper().readTree(captured[0]).path("prompt").asText();
        assertThat(compact).contains("{\"query\":\"问题\"");
        var formatted = new OllamaRerankService("http://127.0.0.1:" + server.getAddress().getPort(),
                "qwen3.5:2b", 1000, "可信评分指令", new ObjectMapper(), true);
        formatted.rerank(request());
        String pretty = new ObjectMapper().readTree(captured[0]).path("prompt").asText();
        assertThat(pretty).contains("\n  \"query\"");
    }

    @Test
    void usesRequestModelWhenProvided() throws Exception {
        String[] captured = new String[1];
        responseBody = "{\"response\":\"{\\\"scores\\\":{\\\"1\\\":0.8}}\"}";
        startServer(captured);
        var result = service("可信评分指令").rerank(RerankRequest.builder().query("指标")
                .candidate(new RerankCandidate("1", "候选")).model(" alternate ").build());
        assertThat(new ObjectMapper().readTree(captured[0]).path("model").asText()).isEqualTo("alternate");
        assertThat(result.model()).isEqualTo("alternate");
    }

    @Test
    void mapsOutOfOrderScoresByIdAndSendsStrictSchema() throws Exception {
        String[] captured = new String[1];
        responseBody = envelope("{\"scores\":{\"1008\":0.12,\"1006\":0.87,\"1005\":1.0}}", "qwen3.5:2b");
        startServer(captured);
        OllamaRerankService service = service("可信评分指令");

        RerankResult result = service.rerank(RerankRequest.builder().query("  呆滞库存占用了多少资金？ ")
                .candidate(new RerankCandidate("1005", "名称：库存金额\n定义：资金占用"))
                .candidate(new RerankCandidate("1006", "名称：滞销\n定义：无销售出库"))
                .candidate(new RerankCandidate("1008", "名称：销售额\n定义：有效订单金额"))
                .build());

        assertThat(result.model()).isEqualTo("qwen3.5:2b");
        assertThat(result.scores()).extracting(RerankResult.RerankScore::id)
                .containsExactly("1005", "1006", "1008");
        assertThat(result.scores()).extracting(RerankResult.RerankScore::index).containsExactly(0, 1, 2);
        assertThat(result.scores()).extracting(RerankResult.RerankScore::score)
                .containsExactly(1.0, 0.87, 0.12);
        JsonNode sent = new ObjectMapper().readTree(captured[0]);
        assertThat(sent.path("model").asText()).isEqualTo("qwen3.5:2b");
        assertThat(sent.path("system").asText()).isEqualTo("可信评分指令");
        assertThat(sent.path("stream").asBoolean()).isFalse();
        assertThat(sent.path("think").asBoolean()).isFalse();
        assertThat(sent.path("options").path("temperature").asInt()).isZero();
        assertThat(sent.path("format").path("properties").path("scores").path("type").asText())
                .isEqualTo("object");
        assertThat(sent.path("format").path("properties").path("scores").path("required").toString())
                .contains("1005", "1006", "1008");
        assertThat(sent.path("format").path("properties").path("scores").path("properties").has("1005"))
                .isTrue();
        assertThat(sent.path("format").path("properties").path("scores").path("properties").has("1006"))
                .isTrue();
        assertThat(sent.path("prompt").asText()).contains("呆滞库存占用了多少资金？", "1005", "1006", "1008")
                .doesNotContain("追问上下文");
    }

    @Test
    void rejectsInvalidInnerResponses() throws Exception {
        List<String> invalid = List.of(
                "not-json",
                "[]",
                "{\"scores\":{},\"extra\":1}",
                "{\"scores\":{\"1\":0.5}}",
                "{\"scores\":{\"1\":0.5,\"1\":0.6,\"2\":0.6}}",
                "{\"scores\":{\"1\":0.5,\"9\":0.6}}",
                "{\"scores\":{\"1\":0.5,\"2\":0.6,\"3\":0.7}}",
                "{\"scores\":{\"1\":0.5,\"2\":{\"score\":0.6}}}",
                "{\"scores\":{\"1\":-0.1,\"2\":0.6}}",
                "{\"scores\":{\"1\":1.01,\"2\":0.6}}",
                "{\"scores\":{\"1\":\"0.5\",\"2\":0.6}}",
                "{\"scores\":{\"1\":0.5,\"2\":0.6}} trailing");
        RerankRequest request = RerankRequest.builder().query("问题")
                .candidate(new RerankCandidate("1", "甲"))
                .candidate(new RerankCandidate("2", "乙"))
                .build();
        for (String inner : invalid) {
            responseBody = envelope(inner, "qwen3.5:2b");
            assertThatThrownBy(() -> service("system").rerank(request))
                    .as("应拒绝内层响应：%s", inner)
                    .isInstanceOf(RerankException.class);
        }
    }

    @Test
    void rejectsOuterErrorsHttpFailureAndInvalidRequests() throws Exception {
        responseBody = "{\"error\":\"model not found\"}";
        assertThatThrownBy(() -> service("system").rerank(request()))
                .isInstanceOf(RerankException.class).hasMessageContaining("model not found");
        responseBody = "{\"done\":true}";
        assertThatThrownBy(() -> service("system").rerank(request()))
                .isInstanceOf(RerankException.class).hasMessageContaining("response");
        status = 500;
        responseBody = "{}";
        assertThatThrownBy(() -> service("system").rerank(request()))
                .isInstanceOf(RerankException.class).hasMessageContaining("500");

        OllamaRerankService offline = new OllamaRerankService("http://127.0.0.1:1", "qwen", 500, "system",
                new ObjectMapper());
        assertThat(offline.supportsDeadline()).isTrue();
        assertThatThrownBy(() -> offline.rerank(request(), Duration.ZERO))
                .isInstanceOf(RerankException.class);
        assertThatThrownBy(() -> offline.rerank(null)).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> offline.rerank(RerankRequest.builder().query(" ").candidate(
                new RerankCandidate("1", "甲")).build())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> offline.rerank(RerankRequest.builder().query("问题").build()))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> offline.rerank(RerankRequest.builder().query("问题")
                .candidate(new RerankCandidate("1", "甲")).candidate(new RerankCandidate("1", "乙")).build()))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("重复");
        assertThatThrownBy(() -> offline.rerank(RerankRequest.builder().query("问题")
                .candidate(new RerankCandidate("1", " ")).build())).isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> offline.rerank(request())).isInstanceOf(RerankException.class);
    }

    private static RerankRequest request() {
        return RerankRequest.builder().query("问题").candidate(new RerankCandidate("1", "甲")).build();
    }

    private static String envelope(String inner, String model) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        var root = mapper.createObjectNode();
        root.put("model", model);
        root.put("response", inner);
        root.put("done", true);
        return mapper.writeValueAsString(root);
    }

    private OllamaRerankService service(String system) throws IOException {
        if (server == null) {
            startServer(new String[1]);
        }
        return new OllamaRerankService("http://127.0.0.1:" + server.getAddress().getPort(), "qwen3.5:2b",
                1000, system, new ObjectMapper());
    }

    private void startServer(String[] captured) throws IOException {
        if (server != null) {
            server.stop(0);
        }
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/generate", exchange -> {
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
