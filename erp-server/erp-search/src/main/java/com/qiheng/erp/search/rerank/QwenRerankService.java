package com.qiheng.erp.search.rerank;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.search.config.RerankProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Qwen3-Reranker-0.6B 的 /v1/rerank HTTP 适配器。
 *
 * <p>逐项读取 results 的 index 和 relevance_score，按 index 映射回候选 ID，不按返回顺序猜测；
 * 数量、重复、越界、非有限值或超出 [0,1] 均视为无效响应。</p>
 */
public final class QwenRerankService implements RerankService {

    private static final Logger log = LoggerFactory.getLogger(QwenRerankService.class);
    private final RerankProperties properties;
    private final ObjectMapper mapper;
    private final HttpClient httpClient;

    public QwenRerankService(RerankProperties properties, ObjectMapper mapper) {
        this.properties = properties;
        this.mapper = mapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.max(100, properties.connectTimeoutMs())))
                .build();
    }

    @Override
    public RerankResult rerank(RerankRequest request) {
        validateRequest(request);
        int size = request.candidates().size();
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("query", request.query().trim());
        body.put("documents", request.candidates().stream().map(RerankCandidate::content).toList());
        body.put("top_n", size);
        String model = request.model() != null && !request.model().isBlank()
                ? request.model() : properties.model();
        if (model != null && !model.isBlank()) {
            body.put("model", model.trim());
        }
        HttpRequest httpRequest;
        try {
            httpRequest = HttpRequest.newBuilder(URI.create(properties.url()))
                    .timeout(Duration.ofMillis(Math.max(100, properties.readTimeoutMs())))
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body), StandardCharsets.UTF_8))
                    .build();
        } catch (IOException | IllegalArgumentException error) {
            throw new RerankException("重排请求构造失败", error);
        }
        long started = System.nanoTime();
        HttpResponse<String> response;
        try {
            response = httpClient.send(httpRequest, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
        } catch (IOException error) {
            throw new RerankException("重排服务调用失败：" + error.getClass().getSimpleName(), error);
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new RerankException("重排服务调用被中断", error);
        }
        long elapsed = (System.nanoTime() - started) / 1_000_000;
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            log.warn("重排服务返回非成功状态 status={} elapsedMs={}", response.statusCode(), elapsed);
            throw new RerankException("重排服务返回状态 " + response.statusCode());
        }
        return parse(response.body(), request, elapsed);
    }

    private RerankResult parse(String body, RerankRequest request, long elapsed) {
        int size = request.candidates().size();
        JsonNode root;
        try {
            root = mapper.readTree(body);
        } catch (IOException error) {
            throw new RerankException("重排服务响应不是合法 JSON", error);
        }
        JsonNode results = root == null ? null : root.get("results");
        if (results == null || !results.isArray()) {
            throw new RerankException("重排响应缺少 results 数组");
        }
        if (results.size() != size) {
            throw new RerankException("重排结果数量不一致：期望 " + size + "，实际 " + results.size());
        }
        List<RerankResult.RerankScore> mapped = new ArrayList<>(size);
        Set<Integer> seen = new HashSet<>();
        for (JsonNode item : results) {
            if (item == null || !item.isObject()) {
                throw new RerankException("重排结果项必须为 JSON 对象");
            }
            JsonNode indexNode = item.get("index");
            JsonNode scoreNode = item.get("relevance_score");
            if (indexNode == null || !indexNode.isIntegralNumber() || !indexNode.canConvertToInt()) {
                throw new RerankException("重排结果缺少合法 index");
            }
            if (scoreNode == null || !scoreNode.isNumber()) {
                throw new RerankException("重排结果缺少合法 relevance_score");
            }
            int index = indexNode.intValue();
            if (index < 0 || index >= size) {
                throw new RerankException("重排结果 index 越界：" + index);
            }
            if (!seen.add(index)) {
                throw new RerankException("重排结果 index 重复：" + index);
            }
            double score = scoreNode.asDouble();
            if (!Double.isFinite(score) || score < 0.0 || score > 1.0) {
                throw new RerankException("重排结果分数超出 [0,1] 或非有限值");
            }
            RerankCandidate candidate = request.candidates().get(index);
            mapped.add(new RerankResult.RerankScore(candidate.id(), index, score));
        }
        mapped.sort(Comparator.comparingInt(RerankResult.RerankScore::index));
        String model = root.hasNonNull("model") ? root.get("model").asText() : null;
        return new RerankResult(model, mapped, elapsed);
    }

    private static void validateRequest(RerankRequest request) {
        if (request == null) {
            throw new IllegalArgumentException("重排请求不能为空");
        }
        if (request.query() == null || request.query().isBlank()) {
            throw new IllegalArgumentException("重排查询文本不能为空");
        }
        List<RerankCandidate> candidates = request.candidates();
        if (candidates.isEmpty()) {
            throw new IllegalArgumentException("重排候选不能为空");
        }
        Set<String> ids = new HashSet<>();
        for (RerankCandidate candidate : candidates) {
            if (candidate == null || candidate.id() == null || candidate.id().isBlank()) {
                throw new IllegalArgumentException("重排候选 ID 不能为空");
            }
            if (!ids.add(candidate.id())) {
                throw new IllegalArgumentException("重排候选 ID 重复：" + candidate.id());
            }
            if (candidate.content() == null || candidate.content().isBlank()) {
                throw new IllegalArgumentException("重排候选内容不能为空：" + candidate.id());
            }
        }
    }
}
