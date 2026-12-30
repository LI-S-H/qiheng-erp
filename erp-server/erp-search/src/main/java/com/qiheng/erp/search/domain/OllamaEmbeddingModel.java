package com.qiheng.erp.search.domain;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.qiheng.erp.search.gpu.LocalGpuConcurrency;
import org.springframework.ai.document.Document;
import org.springframework.ai.embedding.Embedding;
import org.springframework.ai.embedding.EmbeddingModel;
import org.springframework.ai.embedding.EmbeddingRequest;
import org.springframework.ai.embedding.EmbeddingResponse;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 适配本地 Ollama /api/embed 的 Spring AI EmbeddingModel。
 *
 * <p>只把最终检索正文直接送入模型，不添加 Instruct 前缀或标题；严格校验返回条数、顺序、
 * 维度、有限值和非零向量，任何异常都抛出 {@link EmbeddingException} 供上层待重试。</p>
 */
public final class OllamaEmbeddingModel implements EmbeddingModel {

    /** 统一本地 GPU 并发闸门，与 2B 生成/评分共用许可。 */
    private static final LocalGpuConcurrency GPU_GATE = LocalGpuConcurrency.shared();

    private final String url;
    private final String model;
    private final int dimensions;
    private final int timeoutMs;
    private final ObjectMapper mapper;
    private final HttpClient httpClient;

    public OllamaEmbeddingModel(String url, String model, int dimensions, int timeoutMs, ObjectMapper mapper) {
        if (url == null || url.isBlank()) {
            throw new IllegalArgumentException("向量服务地址不能为空");
        }
        if (model == null || model.isBlank()) {
            throw new IllegalArgumentException("向量模型不能为空");
        }
        if (dimensions < 1) {
            throw new IllegalArgumentException("向量维度必须大于零");
        }
        if (timeoutMs < 1) {
            throw new IllegalArgumentException("向量超时必须大于零");
        }
        if (mapper == null) {
            throw new IllegalArgumentException("ObjectMapper 不能为空");
        }
        this.url = trimSlash(url);
        this.model = model.trim();
        this.dimensions = dimensions;
        this.timeoutMs = timeoutMs;
        this.mapper = mapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.min(3000, timeoutMs)))
                .build();
    }

    @Override
    public EmbeddingResponse call(EmbeddingRequest request) {
        if (request == null || request.getInstructions() == null || request.getInstructions().isEmpty()) {
            throw new EmbeddingException("向量输入不能为空");
        }
        List<String> inputs = request.getInstructions();
        for (String input : inputs) {
            if (input == null || input.isBlank()) {
                throw new EmbeddingException("向量输入正文不能为空");
            }
        }
        ObjectNode body = mapper.createObjectNode();
        body.put("model", model);
        ArrayNode inputNode = body.putArray("input");
        inputs.forEach(inputNode::add);
        long deadlineNanos = System.nanoTime() + timeoutMs * 1_000_000L;
        HttpResponse<String> response;
        LocalGpuConcurrency.Lease lease;
        try {
            lease = GPU_GATE.acquire(timeoutMs);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new EmbeddingException("向量服务排队被中断", error);
        }
        if (lease == null) {
            throw new EmbeddingException("向量服务排队超时");
        }
        try {
            long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
            if (remainingMs <= 0) {
                throw new EmbeddingException("向量服务总超时");
            }
            HttpRequest httpRequest;
            try {
                httpRequest = HttpRequest.newBuilder(URI.create(url + "/api/embed"))
                        .timeout(Duration.ofMillis(remainingMs))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body),
                                StandardCharsets.UTF_8))
                        .build();
            } catch (IOException | IllegalArgumentException error) {
                throw new EmbeddingException("向量请求构造失败：" + error.getClass().getSimpleName(), error);
            }
            try {
                response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (IOException error) {
                throw new EmbeddingException("向量服务不可用：" + error.getClass().getSimpleName(), error);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new EmbeddingException("向量服务调用被中断", error);
            }
        } finally {
            lease.close();
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new EmbeddingException("向量服务返回状态 " + response.statusCode());
        }
        JsonNode root;
        try {
            root = mapper.readTree(response.body());
        } catch (IOException error) {
            throw new EmbeddingException("向量服务响应不是合法 JSON", error);
        }
        JsonNode embeddings = root == null ? null : root.get("embeddings");
        if (embeddings == null || !embeddings.isArray()) {
            throw new EmbeddingException("向量服务响应缺少 embeddings 数组");
        }
        if (embeddings.size() != inputs.size()) {
            throw new EmbeddingException("向量返回条数不一致：期望 " + inputs.size() + "，实际 " + embeddings.size());
        }
        List<Embedding> results = new ArrayList<>(inputs.size());
        for (int index = 0; index < embeddings.size(); index++) {
            JsonNode vectorNode = embeddings.get(index);
            if (vectorNode == null || !vectorNode.isArray() || vectorNode.size() != dimensions) {
                throw new EmbeddingException("向量维度不一致，期望 " + dimensions);
            }
            float[] vector = new float[dimensions];
            boolean nonZero = false;
            for (int dimension = 0; dimension < dimensions; dimension++) {
                JsonNode value = vectorNode.get(dimension);
                if (value == null || !value.isNumber()) {
                    throw new EmbeddingException("向量包含非数值元素");
                }
                float number = value.floatValue();
                if (!Float.isFinite(number)) {
                    throw new EmbeddingException("向量包含非有限值");
                }
                vector[dimension] = number;
                if (number != 0.0f) {
                    nonZero = true;
                }
            }
            if (!nonZero) {
                throw new EmbeddingException("向量不能全为零");
            }
            results.add(new Embedding(vector, index));
        }
        return new EmbeddingResponse(results);
    }

    @Override
    public float[] embed(Document document) {
        if (document == null) {
            throw new EmbeddingException("文档不能为空");
        }
        return embed(document.getText());
    }

    @Override
    public List<float[]> embed(List<String> texts) {
        if (texts == null || texts.isEmpty()) {
            return List.of();
        }
        // 覆盖默认方法以保留严格批量校验和顺序保证。
        return embedForResponse(texts).getResults().stream().map(Embedding::getOutput).toList();
    }

    @Override
    public int dimensions() {
        return dimensions;
    }

    public String model() {
        return model;
    }

    private static String trimSlash(String value) {
        String result = value.trim();
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}
