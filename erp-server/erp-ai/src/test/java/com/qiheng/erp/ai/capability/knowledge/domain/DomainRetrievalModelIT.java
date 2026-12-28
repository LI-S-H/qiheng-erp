package com.qiheng.erp.ai.capability.knowledge.domain;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchIndexService;
import com.qiheng.erp.search.config.SearchConfiguration;
import com.qiheng.erp.search.config.SearchProperties;
import com.qiheng.erp.search.domain.EmbeddingService;
import com.qiheng.erp.search.domain.OllamaEmbeddingModel;
import com.qiheng.erp.search.domain.SpringAiEmbeddingService;
import com.qiheng.erp.search.domain.VectorSearchService;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P4 真实本地 2B + 真实 Embedding + 真实 ES 检索与协议验证；使用随机隔离索引并结束后清理。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "ERP_DOMAIN_REAL_IT", matches = "true")
class DomainRetrievalModelIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> FIELDS = List.of("chunkId", "documentId", "parentId", "content",
            "contentHash", "domain", "status", "embeddingModel", "embedding");

    private String alias;
    private Rest5Client restClient;
    private Rest5ClientTransport transport;
    private SearchIndexService indices;
    private SearchDocumentService documents;
    private EmbeddingService embeddings;
    private DomainQueryRewriter rewriter;
    private DomainRerankService rerankService;
    private DomainRetrievalService retrievalService;
    private AiDomainKnowledgeProperties properties;

    @BeforeAll
    void setUp() throws Exception {
        String password = System.getenv("ERP_SEARCH_ES_PASSWORD");
        assertThat(password).isNotBlank();
        alias = "ai_domain_model_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        properties = new AiDomainKnowledgeProperties(true, alias,
                new AiDomainKnowledgeProperties.Embedding("qwen3-embedding:0.6b", 1024, 8,
                        "http://127.0.0.1:11434", 60000),
                new AiDomainKnowledgeProperties.Chunking("domain-v1", 2000, 512, 64, 2),
                new AiDomainKnowledgeProperties.Query(2, 1500, 512),
                new AiDomainKnowledgeProperties.Retrieval(15, 100, 15000),
                new AiDomainKnowledgeProperties.Fusion(5, 0.2, 0.3, 0.2, 0.3, 0.4, 0.60),
                new AiDomainKnowledgeProperties.Llm("qwen3.5:2b-erp-10k", 10240, false, 0,
                        "http://127.0.0.1:11434", 60000, 1024),
                new AiDomainKnowledgeProperties.Rerank(15, 8500, 1024, 716, 1),
                new AiDomainKnowledgeProperties.Parent(0.70, 400),
                new AiDomainKnowledgeProperties.Context(17000, 2000, 6000),
                new AiDomainKnowledgeProperties.Sync(300));
        var searchProperties = new SearchProperties("http://127.0.0.1:9200", "elastic", password, 3000, 10000,
                10, 50, 20, List.of(alias), Map.of(alias, FIELDS));
        var configuration = new SearchConfiguration();
        restClient = configuration.searchRest5Client(searchProperties);
        transport = configuration.searchTransport(restClient);
        ElasticsearchClient client = configuration.elasticsearchClient(transport);
        indices = configuration.searchIndexService(client, restClient, MAPPER);
        documents = configuration.searchDocumentService(client);
        var searchService = configuration.searchService(client, searchProperties);
        var vectorService = new VectorSearchService(client, searchProperties);
        Path indexDefinition = locateRepoRoot().resolve("docs/plans/domain-rag-v1/index.json");
        indices.createIndex(alias, Files.readString(indexDefinition, StandardCharsets.UTF_8));
        var embeddingModel = new OllamaEmbeddingModel("http://127.0.0.1:11434", "qwen3-embedding:0.6b", 1024,
                60000, MAPPER);
        embeddings = new SpringAiEmbeddingService(embeddingModel, "qwen3-embedding:0.6b", 1024, 8);
        rewriter = new DomainQueryRewriter(properties, MAPPER);
        rerankService = new DomainRerankService(properties, MAPPER);
        retrievalService = new DomainRetrievalService(properties, searchService, vectorService, embeddings,
                rerankService);
        seedDocuments();
    }

    @AfterAll
    void tearDown() throws Exception {
        if (indices != null) {
            indices.deleteIndex(alias);
        }
        if (transport != null) {
            transport.close();
        }
        if (restClient != null) {
            restClient.close();
        }
    }

    private void seedDocuments() {
        List<String> contents = List.of(
                "采购退货审核后，待退给供应商的货物会预占仓库库存，导致可用库存减少但账面库存仍然存在。",
                "客户销售退货在确认入库后增加账面库存。",
                "库存积压可能由起订量过大、需求预测偏高或采购批量过大引起。",
                "分析销售额下降应从价格、销量、客户和退货等因素核查。");
        List<float[]> vectors = embeddings.embed(contents);
        long[] ids = {301L, 302L, 303L, 304L};
        List<SearchDocumentService.IndexedDocument> items = new ArrayList<>();
        for (int index = 0; index < contents.size(); index++) {
            Map<String, Object> source = new LinkedHashMap<>();
            source.put("chunkId", ids[index]);
            source.put("documentId", 90L);
            source.put("parentId", 200L);
            source.put("content", contents.get(index));
            source.put("contentHash", com.qiheng.erp.search.domain.KnowledgeTextUtils.sha256(contents.get(index)));
            source.put("domain", "warehouse");
            source.put("status", 1);
            source.put("embeddingModel", "qwen3-embedding:0.6b");
            List<Float> vector = new ArrayList<>();
            for (float value : vectors.get(index)) {
                vector.add(value);
            }
            source.put("embedding", vector);
            items.add(new SearchDocumentService.IndexedDocument(String.valueOf(ids[index]), source, null));
        }
        assertThat(documents.bulkIndex(alias, items, true).hasFailures()).isFalse();
    }

    @Test
    void realTwoBQueryAndRerankPromptsKeepIndependentResponsibilities() {
        var skip = rewriter.rewrite("查昨天销售额", List.of(), List.of(), false);
        assertThat(skip.needRetrieval()).isFalse();
        assertThat(skip.rewrittenQuery()).isNull();
        assertThat(skip.degraded()).isFalse();

        var explain = rewriter.rewrite("查昨天销售额并分析为什么下降", List.of(), List.of(), false);
        assertThat(explain.needRetrieval()).isTrue();
        assertThat(explain.rewrittenQuery()).isNotBlank();
        assertThat(explain.rewrittenQuery()).doesNotContain("{", "needRetrieval", "SELECT");

        var supplierReturn = rewriter.rewrite("给供货商退的货怎么还占库存", List.of(), List.of(), false);
        assertThat(supplierReturn.needRetrieval()).isTrue();
        assertThat(supplierReturn.rewrittenQuery()).isNotBlank();
        assertThat(supplierReturn.rewrittenQuery()).containsAnyOf("供应商", "采购", "退货");

        var forced = rewriter.rewrite("查昨天销售额", List.of(), List.of(), true);
        assertThat(forced.needRetrieval()).isTrue();
        assertThat(forced.rewrittenQuery()).isNotBlank();

        var followUp = rewriter.rewrite("那供应商这边呢？",
                List.of(new org.springframework.ai.chat.messages.UserMessage("为什么仓库里这么多货一直卖不掉？"),
                        new org.springframework.ai.chat.messages.AssistantMessage("可以从需求和采购两端检查积压。")),
                List.of("库存积压的形成原因"), false);
        assertThat(followUp.needRetrieval()).isTrue();
        assertThat(followUp.rewrittenQuery()).containsAnyOf("供应商", "库存", "积压");

        var rerank = rerankService.score("退给供货商的货为什么不能再卖？", "采购退货审核后的库存预占如何影响可用库存？",
                List.of(new DomainRerankCandidate(301, "采购退货审核后，待退给供应商的货物会预占仓库库存。"),
                        new DomainRerankCandidate(302, "客户销售退货在确认入库后增加账面库存。"),
                        new DomainRerankCandidate(303, "用户问候和修改单据格式不需要检索业务知识。")));
        assertThat(rerank.allFailed()).isFalse();
        assertThat(rerank.scores()).containsKeys(301L, 302L, 303L);
        assertThat(rerank.scores().get(301L)).isGreaterThan(rerank.scores().get(302L));
        assertThat(rerank.scores().get(301L)).isGreaterThan(rerank.scores().get(303L));
        assertThat(rerank.scores().get(301L)).isGreaterThanOrEqualTo(0.7);
    }

    @Test
    void realEndToEndRetrievalFindsSupplierReturnStockChunk() {
        var decision = rewriter.rewrite("给供货商退的货怎么还占库存", List.of(), List.of(), false);
        var result = retrievalService.retrieve(decision, "给供货商退的货怎么还占库存", "user_turn", Set.of(), 0, 0);
        assertThat(result.unavailable()).isFalse();
        assertThat(result.trace().routes()).hasSizeGreaterThanOrEqualTo(2);
        assertThat(result.trace().routes()).allMatch(route -> !route.failed());
        assertThat(result.trace().rerankBatches()).isNotEmpty();
        assertThat(result.trace().rerankAllFailed()).isFalse();
        assertThat(result.trace().candidates()).isNotEmpty();
        assertThat(result.trace().passedIds()).contains(301L);
        assertThat(result.passedCandidates()).anyMatch(candidate -> candidate.id() == 301L);
    }

    private Path locateRepoRoot() {
        Path current = Path.of("").toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++) {
            if (Files.isDirectory(current.resolve("docs/plans/domain-rag-v1"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("无法定位仓库根目录");
    }
}
