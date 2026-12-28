package com.qiheng.erp.search.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class OllamaEmbeddingModelTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    @Test
    void encodesBatchInOrderWithDirectBodyAndValidatesDimensions() throws Exception {
        AtomicReference<String> requestBody = new AtomicReference<>();
        HttpServer server = server(exchange -> {
            requestBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            JsonNode request = MAPPER.readTree(requestBody.get());
            List<String> inputs = new ArrayList<>();
            request.get("input").forEach(node -> inputs.add(node.asText()));
            StringBuilder vectors = new StringBuilder();
            for (int index = 0; index < inputs.size(); index++) {
                if (index > 0) {
                    vectors.append(',');
                }
                vectors.append('[');
                for (int dimension = 0; dimension < 4; dimension++) {
                    if (dimension > 0) {
                        vectors.append(',');
                    }
                    vectors.append(dimension == 0 ? index + 1 : 0.1);
                }
                vectors.append(']');
            }
            respond(exchange, 200, "{\"embeddings\":[" + vectors + "]}");
        });
        try {
            var model = new OllamaEmbeddingModel("http://127.0.0.1:" + server.getAddress().getPort(),
                    "qwen3-embedding:0.6b", 4, 3000, MAPPER);
            List<float[]> vectors = model.embed(List.of("第一段正文", "第二段正文"));
            assertThat(vectors).hasSize(2);
            assertThat(vectors.get(0)[0]).isEqualTo(1.0f);
            assertThat(vectors.get(1)[0]).isEqualTo(2.0f);
            assertThat(MAPPER.readTree(requestBody.get()).get("model").asText()).isEqualTo("qwen3-embedding:0.6b");
            assertThat(MAPPER.readTree(requestBody.get()).get("input").get(0).asText()).isEqualTo("第一段正文");
            assertThat(requestBody.get()).doesNotContain("Instruct", "为");
            assertThat(model.dimensions()).isEqualTo(4);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void rejectsWrongCountWrongDimensionZeroVectorNonFiniteAndBlankInput() throws Exception {
        HttpServer server = server(exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode request = MAPPER.readTree(body);
            int count = request.get("input").size();
            String response = switch (count) {
                case 1 -> "{\"embeddings\":[[0,0,0,0]]}";
                case 2 -> "{\"embeddings\":[[1,0,0,0],[1,0,0,0],[1,0,0,0]]}";
                case 3 -> "{\"embeddings\":[[1,0],[1,0,0,0],[1,0,0,0]]}";
                default -> "{\"embeddings\":[[1,0,0,0],[\"NaN\",0,0,0],[1,0,0,0],[1,0,0,0]]}";
            };
            respond(exchange, 200, response);
        });
        try {
            var model = new OllamaEmbeddingModel("http://127.0.0.1:" + server.getAddress().getPort(),
                    "qwen3-embedding:0.6b", 4, 3000, MAPPER);
            assertThatThrownBy(() -> model.embed(List.of("单条"))).isInstanceOf(EmbeddingException.class)
                    .hasMessageContaining("全为零");
            assertThatThrownBy(() -> model.embed(List.of("一", "二"))).isInstanceOf(EmbeddingException.class)
                    .hasMessageContaining("条数");
            assertThatThrownBy(() -> model.embed(List.of("一", "二", "三"))).isInstanceOf(EmbeddingException.class)
                    .hasMessageContaining("维度");
            assertThatThrownBy(() -> model.embed(List.of("一", "二", "三", "四")))
                    .isInstanceOf(EmbeddingException.class).hasMessageContaining("非数值");
            assertThatThrownBy(() -> model.embed(List.of(" "))).isInstanceOf(EmbeddingException.class)
                    .hasMessageContaining("不能为空");
        } finally {
            server.stop(0);
        }
    }

    @Test
    void treatsNetworkTimeoutAndHttpErrorAsUnavailable() throws Exception {
        HttpServer server = server(exchange -> {
            try {
                Thread.sleep(400);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            respond(exchange, 200, "{\"embeddings\":[[1,0,0,0]]}");
        });
        try {
            var model = new OllamaEmbeddingModel("http://127.0.0.1:" + server.getAddress().getPort(),
                    "qwen3-embedding:0.6b", 4, 120, MAPPER);
            assertThatThrownBy(() -> model.embed(List.of("超时"))).isInstanceOf(EmbeddingException.class)
                    .hasMessageContaining("不可用");
        } finally {
            server.stop(0);
        }
        HttpServer errorServer = server(exchange -> respond(exchange, 500, "{\"error\":\"boom\"}"));
        try {
            var model = new OllamaEmbeddingModel("http://127.0.0.1:" + errorServer.getAddress().getPort(),
                    "qwen3-embedding:0.6b", 4, 3000, MAPPER);
            assertThatThrownBy(() -> model.embed(List.of("失败"))).isInstanceOf(EmbeddingException.class)
                    .hasMessageContaining("500");
        } finally {
            errorServer.stop(0);
        }
    }

    @Test
    void serviceBatchesEightAndKeepsOrder() {
        List<Integer> batchSizes = new ArrayList<>();
        EmbeddingModel fake = new EmbeddingModel() {
            @Override
            public EmbeddingResponse call(EmbeddingRequest request) {
                throw new UnsupportedOperationException();
            }

            @Override
            public float[] embed(org.springframework.ai.document.Document document) {
                return new float[]{1, 0};
            }

            @Override
            public List<float[]> embed(List<String> texts) {
                batchSizes.add(texts.size());
                List<float[]> result = new ArrayList<>();
                for (String text : texts) {
                    result.add(new float[]{Float.parseFloat(text), 1});
                }
                return result;
            }
        };
        var service = new SpringAiEmbeddingService(fake, "m", 2, 8);
        List<String> inputs = new ArrayList<>();
        for (int index = 1; index <= 10; index++) {
            inputs.add(String.valueOf(index));
        }
        List<float[]> vectors = service.embed(inputs);
        assertThat(batchSizes).containsExactly(8, 2);
        assertThat(vectors).hasSize(10);
        assertThat(vectors.get(0)[0]).isEqualTo(1f);
        assertThat(vectors.get(9)[0]).isEqualTo(10f);
        assertThatThrownBy(() -> service.embed(List.of("1", "x"))).isInstanceOf(EmbeddingException.class);
    }

    private interface Handler {
        void handle(HttpExchange exchange) throws IOException;
    }

    private HttpServer server(Handler handler) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/embed", exchange -> {
            try {
                handler.handle(exchange);
            } catch (RuntimeException error) {
                respond(exchange, 500, "{\"error\":\"test\"}");
            } finally {
                exchange.close();
            }
        });
        server.start();
        return server;
    }

    private static void respond(HttpExchange exchange, int status, String body) throws IOException {
        byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
        exchange.getResponseHeaders().add("Content-Type", "application/json; charset=utf-8");
        exchange.sendResponseHeaders(status, bytes.length);
        exchange.getResponseBody().write(bytes);
    }
}
