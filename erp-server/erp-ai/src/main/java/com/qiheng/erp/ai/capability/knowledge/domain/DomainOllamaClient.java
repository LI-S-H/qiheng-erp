package com.qiheng.erp.ai.capability.knowledge.domain;

import com.qiheng.erp.search.gpu.LocalGpuConcurrency;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;


/**
 * 领域 2B 模型统一传输适配：/api/generate，关闭思考和流式，temperature=0，
 * 显式传入 num_ctx 和 num_predict，返回 response 文本供各自协议严格解析。
 */
final class DomainOllamaClient {

    private static final Logger log = LoggerFactory.getLogger(DomainOllamaClient.class);
    /** 统一本地 GPU 并发闸门，与指标/流程/本地向量共用许可。 */
    private static final LocalGpuConcurrency GPU_GATE = LocalGpuConcurrency.shared();

    private final AiDomainKnowledgeProperties.Llm llm;
    private final ObjectMapper mapper;
    private final HttpClient httpClient;

    DomainOllamaClient(AiDomainKnowledgeProperties.Llm llm, ObjectMapper mapper) {
        if (llm == null || mapper == null) {
            throw new IllegalArgumentException("领域 2B 配置与 ObjectMapper 不能为空");
        }
        this.llm = llm;
        this.mapper = mapper;
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(Duration.ofMillis(Math.min(3000, llm.timeoutMs())))
                .build();
    }

    String generate(String systemPrompt, String dataJson, ObjectNode schema, int numPredict, Duration timeout) {
        if (systemPrompt == null || systemPrompt.isBlank() || dataJson == null || schema == null) {
            throw new DomainModelException("领域 2B 请求缺少系统提示、数据或输出协议");
        }
        Duration effectiveTimeout = timeout == null || timeout.isZero() || timeout.isNegative()
                ? Duration.ofMillis(llm.timeoutMs())
                : Duration.ofMillis(Math.min(llm.timeoutMs(), timeout.toMillis()));
        int predict = Math.max(1, Math.min(llm.numPredict(), numPredict));
        ObjectNode body = mapper.createObjectNode();
        body.put("model", llm.model());
        body.put("system", systemPrompt);
        body.put("prompt", dataJson);
        body.put("stream", false);
        body.put("think", llm.think());
        body.set("format", schema);
        ObjectNode options = body.putObject("options");
        options.put("temperature", llm.temperature());
        options.put("num_ctx", llm.context());
        options.put("num_predict", predict);
        long deadlineNanos = System.nanoTime() + effectiveTimeout.toMillis() * 1_000_000L;
        HttpResponse<String> response;
        long queueStarted = System.nanoTime();
        LocalGpuConcurrency.Lease lease;
        try {
            lease = GPU_GATE.acquire(effectiveTimeout.toMillis());
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new DomainModelException("领域 2B 排队被中断", error);
        }
        if (lease == null) {
            throw new DomainModelException("领域 2B 服务排队超时");
        }
        long queuedMillis = (System.nanoTime() - queueStarted) / 1_000_000;
        if (queuedMillis > 100) {
            log.info("领域 2B GPU 调用排队 queueMillis={} model={}", queuedMillis, llm.model());
        }
        try {
            long remainingMs = (deadlineNanos - System.nanoTime()) / 1_000_000L;
            if (remainingMs <= 0) {
                throw new DomainModelException("领域 2B 服务总超时");
            }
            HttpRequest request;
            try {
                request = HttpRequest.newBuilder(URI.create(trimSlash(llm.url()) + "/api/generate"))
                        .timeout(Duration.ofMillis(remainingMs))
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(mapper.writeValueAsString(body),
                                StandardCharsets.UTF_8))
                        .build();
            } catch (IOException | IllegalArgumentException error) {
                throw new DomainModelException("领域 2B 请求构造失败：" + error.getClass().getSimpleName(), error);
            }
            try {
                response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            } catch (IOException error) {
                throw new DomainModelException("领域 2B 服务不可用：" + error.getClass().getSimpleName(), error);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new DomainModelException("领域 2B 调用被中断", error);
            }
        } finally {
            lease.close();
        }
        if (response.statusCode() < 200 || response.statusCode() >= 300) {
            throw new DomainModelException("领域 2B 服务返回状态 " + response.statusCode());
        }
        try {
            JsonNode root = mapper.readTree(response.body());
            JsonNode text = root == null ? null : root.get("response");
            if (text == null || !text.isTextual() || text.asText().isBlank()) {
                throw new DomainModelException("领域 2B 响应缺少 response 文本");
            }
            return text.asText();
        } catch (IOException error) {
            throw new DomainModelException("领域 2B 响应外层不是合法 JSON", error);
        }
    }

    AiDomainKnowledgeProperties.Llm llm() {
        return llm;
    }

    private static String trimSlash(String value) {
        String result = value.trim();
        while (result.endsWith("/")) {
            result = result.substring(0, result.length() - 1);
        }
        return result;
    }
}
