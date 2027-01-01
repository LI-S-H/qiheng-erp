package com.qiheng.erp.ai.capability.knowledge.metric;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.config.properties.AiMetricProperties;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OllamaMetricExtractorTest {

    @Test
    void parsesDedupesAndChecksResponseSchema() throws Exception {
        String[] captured = new String[1];
        String response = "{\"needRetrieval\":true,\"metrics\":[\"库存周转率\",\"库存周转率\",\" \"],\"keywords\":[\"滞销\",\"动销慢\"]}";
        HttpServer server = server(captured, response);
        try {
            AiMetricProperties properties = new AiMetricProperties(true, "ai_metric", 10, 5f, 4f, 3f, 1f, 2, 20, 12000, 30, 3, true, 256, 5000,
                    new AiMetricProperties.Extractor("http://127.0.0.1:" + server.getAddress().getPort(),
                            "qwen3.5:2b", 3000, 4, 32, 8192),
                new AiMetricProperties.Fusion(5, 0.5, 0.3, 0.2, 0.0, 0.7, 4), false);
            OllamaMetricExtractor extractor = new OllamaMetricExtractor(properties, new ObjectMapper());
            MetricExtraction extraction = extractor.extract("哪些商品卖得慢", "用户：上次问库存", List.of("库存周转率", "库存金额"));
            assertThat(extraction.metrics()).containsExactly("库存周转率");
            assertThat(extraction.keywords()).containsExactly("滞销", "动销慢");
            JsonNode sent = new ObjectMapper().readTree(captured[0]);
            assertThat(sent.path("stream").asBoolean()).isFalse();
            assertThat(sent.path("think").asBoolean()).isFalse();
            assertThat(sent.path("options").path("temperature").asInt()).isZero();
            assertThat(sent.path("system").asText()).contains("needRetrieval", "指标知识");
            assertThat(extraction.needRetrieval()).isTrue();
            assertThat(java.util.HexFormat.of().formatHex(java.security.MessageDigest.getInstance("SHA-256")
                    .digest(sent.path("system").asText().getBytes(StandardCharsets.UTF_8))))
                    .isEqualTo("14d8fb4ba83f2b3c75214e24df2cbd4fcf2696714f3d86b2972b23e5dbbe285b");
            assertThat(sent.path("format").path("required").toString()).contains("needRetrieval", "metrics", "keywords");
            assertThat(sent.path("prompt").asText()).contains("可用指标名称：库存周转率、库存金额", "用户问题：哪些商品卖得慢");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsExtraFieldsTooManyTermsAndOversizedTerm() throws Exception {
        List<String> invalid = List.of(
                "{\"needRetrieval\":true,\"metrics\":[\"a\"],\"keywords\":[],\"extra\":1}",
                "{\"needRetrieval\":true,\"metrics\":[\"1\",\"2\",\"3\",\"4\",\"5\"],\"keywords\":[]}",
                "{\"needRetrieval\":true,\"metrics\":[\"" + "长".repeat(40) + "\"],\"keywords\":[]}",
                "{\"needRetrieval\":true,\"metrics\":[],\"keywords\":[]}");
        for (int index = 0; index < invalid.size(); index++) {
            String response = invalid.get(index);
            HttpServer server = server(new String[1], response);
            try {
                AiMetricProperties properties = new AiMetricProperties(true, "ai_metric", 10, 5f, 4f, 3f, 1f, 2, 20, 12000, 30, 3, true, 256, 5000,
                        new AiMetricProperties.Extractor("http://127.0.0.1:" + server.getAddress().getPort(),
                                "qwen3.5:2b", 3000, 4, 32, 8192),
                new AiMetricProperties.Fusion(5, 0.5, 0.3, 0.2, 0.0, 0.7, 4), false);
                OllamaMetricExtractor extractor = new OllamaMetricExtractor(properties, new ObjectMapper());
                if (index == invalid.size() - 1) {
                    assertThat(extractor.extract("闲聊", "", List.of()).isEmpty()).isTrue();
                } else {
                    assertThatThrownBy(() -> extractor.extract("问题", "", List.of()))
                            .isInstanceOf(MetricExtractionException.class);
                }
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void rejectsInvalidJsonSchemaAndHttpFailures() throws Exception {
        List<String> invalidOutputs = List.of(
                "not-json",
                "{\"metrics\":[],\"keywords\":[]}",
                "{\"needRetrieval\":\"false\",\"metrics\":[],\"keywords\":[]}",
                "{\"needRetrieval\":false,\"metrics\":[\"销量\"],\"keywords\":[]}",
                "{\"needRetrieval\":false,\"metrics\":[],\"keywords\":[\"库存\"]}",
                "{\"needRetrieval\":true,\"needRetrieval\":false,\"metrics\":[],\"keywords\":[]}",
                "{\"needRetrieval\":false,\"metrics\":[],\"keywords\":[]} {}",
                "[]",
                "{\"needRetrieval\":true,\"metrics\":[]}",
                "{\"needRetrieval\":true,\"metrics\":\"字符串\",\"keywords\":[]}",
                "{\"needRetrieval\":true,\"metrics\":[1],\"keywords\":[]}",
                "{\"needRetrieval\":true,\"metrics\":[\"库存\"],\"keywords\":[\"1\",\"2\",\"3\",\"4\",\"5\"]}");
        for (String output : invalidOutputs) {
            HttpServer server = server(new String[1], output);
            try {
                OllamaMetricExtractor extractor = extractor("http://127.0.0.1:" + server.getAddress().getPort());
                assertThatThrownBy(() -> extractor.extract("问题", "", List.of()))
                        .as("非法输出应被拒绝：%s", output)
                        .isInstanceOf(MetricExtractionException.class);
            } finally {
                server.stop(0);
            }
        }

        HttpServer malformedOuter = rawServer(new String[1], "not-json", 200);
        try {
            OllamaMetricExtractor extractor =
                    extractor("http://127.0.0.1:" + malformedOuter.getAddress().getPort());
            assertThatThrownBy(() -> extractor.extract("问题", "", List.of()))
                    .isInstanceOf(MetricExtractionException.class);
        } finally {
            malformedOuter.stop(0);
        }

        HttpServer missingResponse = rawServer(new String[1], "{\"done\":true}", 200);
        try {
            OllamaMetricExtractor extractor =
                    extractor("http://127.0.0.1:" + missingResponse.getAddress().getPort());
            assertThatThrownBy(() -> extractor.extract("问题", "", List.of()))
                    .isInstanceOf(MetricExtractionException.class).hasMessageContaining("response");
        } finally {
            missingResponse.stop(0);
        }

        HttpServer nonTextResponse = rawServer(new String[1], "{\"response\":123}", 200);
        try {
            OllamaMetricExtractor extractor =
                    extractor("http://127.0.0.1:" + nonTextResponse.getAddress().getPort());
            assertThatThrownBy(() -> extractor.extract("问题", "", List.of()))
                    .isInstanceOf(MetricExtractionException.class).hasMessageContaining("response");
        } finally {
            nonTextResponse.stop(0);
        }

        HttpServer httpError = rawServer(new String[1], "{}", 500);
        try {
            OllamaMetricExtractor extractor = extractor("http://127.0.0.1:" + httpError.getAddress().getPort());
            assertThatThrownBy(() -> extractor.extract("问题", "", List.of()))
                    .isInstanceOf(MetricExtractionException.class).hasMessageContaining("500");
        } finally {
            httpError.stop(0);
        }

        OllamaMetricExtractor offline = extractor("http://127.0.0.1:1");
        assertThatThrownBy(() -> offline.extract("问题", "", List.of()))
                .isInstanceOf(MetricExtractionException.class);
    }

    @Test
    void blankQuestionSkipsHttpWhileFenceMaxTermsAndTruncatedPromptAreHandled() throws Exception {
        String[] captured = new String[1];
        String fenced = "```json\n" + "{\"needRetrieval\":true,\"metrics\":[\"一\",\"二\",\"三\",\"四\"],"
                + "\"keywords\":[\"甲\",\"乙\",\"丙\",\"丁\"]}" + "\n```";
        HttpServer server = server(captured, fenced);
        try {
            OllamaMetricExtractor extractor = extractor("http://127.0.0.1:" + server.getAddress().getPort());
            // 空白问题不发起请求
            assertThat(extractor.extract("   ", "历史", List.of("名称")).isEmpty()).isTrue();
            assertThat(captured[0]).isNull();

            String longName = "名".repeat(100);
            MetricExtraction extraction = extractor.extract(
                    "问题", "开头历史" + "旧".repeat(1300) + "尾部历史",
                    List.of(longName, "甲".repeat(100), "乙".repeat(100), "丙".repeat(100),
                            "丁".repeat(100), "戊".repeat(100)));
            assertThat(extraction.metrics()).containsExactly("一", "二", "三", "四");
            assertThat(extraction.keywords()).containsExactly("甲", "乙", "丙", "丁");
            JsonNode sent = new ObjectMapper().readTree(captured[0]);
            String prompt = sent.path("prompt").asText();
            // 字符保护在完整名称边界停止，不能留下半个指标名。
            assertThat(prompt).contains("可用指标名称：" + longName + "、" + "甲".repeat(100)
                    + "、" + "乙".repeat(100) + "、" + "丙".repeat(100));
            assertThat(prompt).doesNotContain("丁".repeat(100), "戊".repeat(100), "名".repeat(101));
            assertThat(prompt).contains("尾部历史").doesNotContain("开头历史");
            assertThat(sent.path("format").path("properties").path("metrics").path("maxItems").asInt())
                    .isEqualTo(4);
            assertThat(sent.path("format").path("patternProperties").isMissingNode()).isTrue();
            assertThat(sent.path("format").path("additionalProperties").asBoolean()).isFalse();

        } finally {
            server.stop(0);
        }
        String[] emptyCaptured = new String[1];
        HttpServer emptyServer = server(emptyCaptured, "{\"needRetrieval\":false,\"metrics\":[],\"keywords\":[]}");
        try {
            OllamaMetricExtractor extractor =
                    extractor("http://127.0.0.1:" + emptyServer.getAddress().getPort());
            assertThat(extractor.extract("问题", "", List.of()).needRetrieval()).isFalse();
            JsonNode emptyPrompt = new ObjectMapper().readTree(emptyCaptured[0]);
            assertThat(emptyPrompt.path("prompt").asText())
                    .contains("可用指标名称：无", "必要历史：无");
        } finally {
            emptyServer.stop(0);
        }
    }

    @Test
    void acceptsSingleLineFenceWithoutNewline() throws Exception {
        String[] captured = new String[1];
        HttpServer server = server(captured, "```json{\"needRetrieval\":true,\"metrics\":[\"库存金额\"],\"keywords\":[]}```");
        try {
            MetricExtraction extraction = extractor("http://127.0.0.1:" + server.getAddress().getPort())
                    .extract("库存金额", "", List.of());
            assertThat(extraction.metrics()).containsExactly("库存金额");
            assertThat(extraction.keywords()).isEmpty();
        } finally {
            server.stop(0);
        }
    }

    private static OllamaMetricExtractor extractor(String url) {
        AiMetricProperties properties = new AiMetricProperties(true, "ai_metric", 10, 5f, 4f, 3f, 1f, 2, 20, 12000, 30, 3, true, 256, 5000,
                new AiMetricProperties.Extractor(url, "qwen3.5:2b", 1000, 4, 32, 8192),
                new AiMetricProperties.Fusion(5, 0.5, 0.3, 0.2, 0.0, 0.7, 4), false);
        return new OllamaMetricExtractor(properties, new ObjectMapper());
    }

    private static HttpServer rawServer(String[] captured, String body, int status) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/generate", exchange -> {
            captured[0] = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(status, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        return server;
    }

    private static HttpServer server(String[] captured, String response) throws Exception {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/generate", exchange -> {
            captured[0] = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String body = new ObjectMapper().writeValueAsString(java.util.Map.of("response", response));
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream output = exchange.getResponseBody()) {
                output.write(bytes);
            }
        });
        server.start();
        return server;
    }
}
