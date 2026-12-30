package com.qiheng.erp.ai.capability.knowledge;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.common.model.ConversationTurn;
import com.qiheng.erp.ai.capability.knowledge.domain.DomainQueryRewriter;
import com.qiheng.erp.ai.capability.knowledge.metric.MetricExtractionException;
import com.qiheng.erp.ai.capability.knowledge.metric.OllamaMetricExtractor;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessQueryRewriter;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.config.properties.AiMetricProperties;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.search.domain.OllamaEmbeddingModel;
import com.qiheng.erp.search.gpu.LocalGpuConcurrency;
import com.qiheng.erp.search.rerank.OllamaRerankService;
import com.qiheng.erp.search.rerank.RerankCandidate;
import com.qiheng.erp.search.rerank.RerankException;
import com.qiheng.erp.search.rerank.RerankRequest;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.junit.jupiter.api.Assumptions.assumeTrue;

/** 指标/领域/流程本地 2B 客户端共用同一 GPU 闸门：排队超时、异常释放与线程内重入不死锁。 */
class SharedGpuGateClientsTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();

    private AiMetricProperties metricProperties(int port, int timeoutMs) {
        return new AiMetricProperties(true, "ai_metric", 10, 5f, 4f, 3f, 1f, 0.7, 2, 20, 12000,
                30, 3, true,
                new AiMetricProperties.Extractor("http://127.0.0.1:" + port, "qwen3.5:2b", timeoutMs, 4, 32));
    }

    private AiProcessKnowledgeProperties processProperties(int port, int timeoutMs) {
        return new AiProcessKnowledgeProperties(true, "ai_process_knowledge", null, null,
                null, null,
                new AiProcessKnowledgeProperties.Llm("qwen3.5:2b-erp-10k", 10240, false, 0,
                        "http://127.0.0.1:" + port, timeoutMs, 1024),
                null, null);
    }

    private AiDomainKnowledgeProperties domainProperties(int port, int timeoutMs) {
        return new AiDomainKnowledgeProperties(true, "ai_domain_knowledge",
                new AiDomainKnowledgeProperties.Embedding("qwen3-embedding:0.6b", 1024, 8,
                        "http://127.0.0.1:" + port, 5000),
                new AiDomainKnowledgeProperties.Chunking("domain-v1", 2000, 512, 64, 2),
                new AiDomainKnowledgeProperties.Query(2, 1500, 512),
                new AiDomainKnowledgeProperties.Retrieval(15, 100, 5000),
                new AiDomainKnowledgeProperties.Fusion(5, 0.2, 0.3, 0.2, 0.3, 0.4, 0.60),
                new AiDomainKnowledgeProperties.Llm("qwen3.5:2b-erp-10k", 10240, false, 0,
                        "http://127.0.0.1:" + port, timeoutMs, 512),
                new AiDomainKnowledgeProperties.Rerank(15, 8500, 1024, 716, 1),
                new AiDomainKnowledgeProperties.Parent(0.70, 400),
                new AiDomainKnowledgeProperties.Context(17000, 2000, 6000),
                new AiDomainKnowledgeProperties.Sync(300));
    }

    private HttpServer server(int status, String responseText) throws IOException {
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/api/generate", exchange -> {
            exchange.getRequestBody().readAllBytes();
            byte[] bytes = responseText.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(status, bytes.length);
            exchange.getResponseBody().write(bytes);
            exchange.close();
        });
        server.start();
        return server;
    }

    @Test
    void allThreeClientsQueueBehindSharedGateAndTimeoutWithoutLeakingPermit() throws Exception {
        int before = LocalGpuConcurrency.shared().availablePermits();
        assumeTrue(before > 0);
        try (GateHold ignored = GateHold.acquireAll()) {
            assertThat(LocalGpuConcurrency.shared().availablePermits()).isZero();
            try (ServerHolder ignoredServer = new ServerHolder(server(200,
                    "{\"metrics\":[],\"keywords\":[]}"))) {
                // 实际端口不使用：排队阶段即超时
                int port = 1;
                long started = System.nanoTime();
                assertThatThrownBy(() -> callOnWorker(() ->
                        new OllamaMetricExtractor(metricProperties(port, 120), MAPPER)
                                .extract("库存情况", "", List.of(), java.time.Duration.ofMillis(120))))
                        .hasRootCauseInstanceOf(MetricExtractionException.class)
                        .hasRootCauseMessage("指标提取服务排队超时");
                assertThat(elapsedMillis(started)).isLessThan(1500);

                started = System.nanoTime();
                var processDecision = callOnWorker(() ->
                        new ProcessQueryRewriter(processProperties(port, 120), MAPPER)
                                .rewrite("怎么创建采购订单", List.of(), false));
                assertThat(processDecision.degraded()).isTrue();
                assertThat(processDecision.error()).contains("排队超时");
                assertThat(elapsedMillis(started)).isLessThan(1500);

                started = System.nanoTime();
                var domainDecision = callOnWorker(() ->
                        new DomainQueryRewriter(domainProperties(port, 120), MAPPER)
                                .rewrite("库存积压原因是什么", List.of(new ConversationTurn("问", "答")),
                                        List.of(), false));
                assertThat(domainDecision.degraded()).isTrue();
                assertThat(domainDecision.error()).contains("排队超时");
                assertThat(elapsedMillis(started)).isLessThan(1500);
            }
        }
        assertThat(LocalGpuConcurrency.shared().availablePermits()).isEqualTo(before);
    }

    @Test
    void embeddingAndRerankAlsoQueueBehindSharedGateAndTimeout() throws Exception {
        int before = LocalGpuConcurrency.shared().availablePermits();
        assumeTrue(before > 0);
        try (GateHold ignored = GateHold.acquireAll()) {
            assertThat(LocalGpuConcurrency.shared().availablePermits()).isZero();
            long started = System.nanoTime();
            assertThatThrownBy(() -> callOnWorker(() ->
                    new OllamaEmbeddingModel("http://127.0.0.1:1", "qwen3-embedding:0.6b", 1024, 120, MAPPER)
                            .embed("库存情况")))
                    .hasRootCauseInstanceOf(com.qiheng.erp.search.domain.EmbeddingException.class)
                    .hasRootCauseMessage("向量服务排队超时");
            assertThat(elapsedMillis(started)).isLessThan(1500);
            started = System.nanoTime();
            var request = RerankRequest.builder().query("库存情况")
                    .candidate(new RerankCandidate("c1", "库存周转率")).build();
            assertThatThrownBy(() -> callOnWorker(() ->
                    new OllamaRerankService("http://127.0.0.1:1", "qwen3.5:2b", 120, "评分指令", MAPPER)
                            .rerank(request)))
                    .hasRootCauseInstanceOf(RerankException.class)
                    .hasRootCauseMessage("重排服务排队超时");
            assertThat(elapsedMillis(started)).isLessThan(1500);
        }
        assertThat(LocalGpuConcurrency.shared().availablePermits()).isEqualTo(before);
    }

    @Test
    void sameThreadNestedCallReusesSharedPermitWithoutDeadlock() throws Exception {
        int before = LocalGpuConcurrency.shared().availablePermits();
        assumeTrue(before > 0);
        String inner = "{\"needRetrieval\":true,\"processNames\":[\"采购订单\"],\"operationNames\":[\"创建采购订单\"],"
                + "\"rewrittenQuery\":\"创建采购订单\"}";
        try (ServerHolder server = new ServerHolder(server(200,
                MAPPER.writeValueAsString(java.util.Map.of("response", inner))));
             LocalGpuConcurrency.Lease lease = LocalGpuConcurrency.shared().acquire(1000)) {
            assertThat(lease).isNotNull();
            var decision = new ProcessQueryRewriter(processProperties(server.port(), 2000), MAPPER)
                    .rewrite("采购订单怎么创建", List.of(), false);
            assertThat(decision.degraded()).isFalse();
            assertThat(decision.needRetrieval()).isTrue();
        }
        assertThat(LocalGpuConcurrency.shared().availablePermits()).isEqualTo(before);
    }

    @Test
    void clientHttpFailureReleasesSharedPermitForAllThreeClients() throws Exception {
        int before = LocalGpuConcurrency.shared().availablePermits();
        assumeTrue(before > 0);
        try (ServerHolder server = new ServerHolder(server(500, "{\"error\":\"test\"}"))) {
            int port = server.port();
            assertThatThrownBy(() -> new OllamaMetricExtractor(metricProperties(port, 1500), MAPPER)
                    .extract("库存情况", "", List.of()))
                    .isInstanceOf(MetricExtractionException.class);
            assertThat(LocalGpuConcurrency.shared().availablePermits()).isEqualTo(before);

            var processDecision = new ProcessQueryRewriter(processProperties(port, 1500), MAPPER)
                    .rewrite("怎么创建采购订单", List.of(), false);
            assertThat(processDecision.degraded()).isTrue();
            assertThat(LocalGpuConcurrency.shared().availablePermits()).isEqualTo(before);

            var domainDecision = new DomainQueryRewriter(domainProperties(port, 1500), MAPPER)
                    .rewrite("库存积压原因是什么", List.of(new ConversationTurn("问", "答")), List.of(), false);
            assertThat(domainDecision.degraded()).isTrue();
            assertThat(LocalGpuConcurrency.shared().availablePermits()).isEqualTo(before);
        }
    }

    private <T> T callOnWorker(Callable<T> action) throws Exception {
        ExecutorService executor = Executors.newSingleThreadExecutor();
        try {
            Future<T> future = executor.submit(action);
            return future.get(5, TimeUnit.SECONDS);
        } finally {
            executor.shutdownNow();
        }
    }

    private static long elapsedMillis(long startedNanos) {
        return (System.nanoTime() - startedNanos) / 1_000_000;
    }

    private static final class ServerHolder implements AutoCloseable {
        private final HttpServer server;

        private ServerHolder(HttpServer server) {
            this.server = server;
        }

        private int port() {
            return server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
        }
    }

    /** 占满共享闸门全部许可，确保测试排队行为不依赖默认许可数。 */
    private static final class GateHold implements AutoCloseable {
        private final ExecutorService holders;
        private final CountDownLatch release;

        private GateHold(ExecutorService holders, CountDownLatch release) {
            this.holders = holders;
            this.release = release;
        }

        static GateHold acquireAll() throws Exception {
            int permits = LocalGpuConcurrency.shared().availablePermits();
            ExecutorService holders = Executors.newFixedThreadPool(Math.max(1, permits));
            CountDownLatch acquired = new CountDownLatch(permits);
            CountDownLatch release = new CountDownLatch(1);
            List<Future<?>> futures = new ArrayList<>();
            for (int index = 0; index < permits; index++) {
                futures.add(holders.submit(() -> {
                    try (LocalGpuConcurrency.Lease lease = LocalGpuConcurrency.shared().acquire(2000)) {
                        if (lease == null) {
                            return;
                        }
                        acquired.countDown();
                        release.await(10, TimeUnit.SECONDS);
                    } catch (InterruptedException error) {
                        Thread.currentThread().interrupt();
                    }
                }));
            }
            if (!acquired.await(5, TimeUnit.SECONDS)) {
                release.countDown();
                holders.shutdownNow();
                throw new IllegalStateException("无法占满共享 GPU 闸门");
            }
            return new GateHold(holders, release);
        }

        @Override
        public void close() {
            release.countDown();
            holders.shutdownNow();
            try {
                holders.awaitTermination(3, TimeUnit.SECONDS);
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
            }
        }
    }
}
