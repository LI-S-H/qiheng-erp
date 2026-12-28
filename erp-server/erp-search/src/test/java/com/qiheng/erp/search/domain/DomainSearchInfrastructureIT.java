package com.qiheng.erp.search.domain;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.search.KeywordSearchRequest;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchIndexService;
import com.qiheng.erp.search.SearchScope;
import com.qiheng.erp.search.SearchService;
import com.qiheng.erp.search.config.SearchConfiguration;
import com.qiheng.erp.search.config.SearchProperties;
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
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * P2 真实 ES + 真实 Ollama 向量集成测试；只使用随机隔离索引并在结束后清理。
 * 需要环境变量 ERP_SEARCH_ES_PASSWORD 与 ERP_DOMAIN_REAL_IT=true。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "ERP_DOMAIN_REAL_IT", matches = "true")
class DomainSearchInfrastructureIT {

    private static final List<String> FIELDS = List.of("chunkId", "documentId", "parentId", "content",
            "contentHash", "domain", "status", "embeddingModel", "embedding");

    private final ObjectMapper mapper = new ObjectMapper();
    private String alias;
    private Rest5Client restClient;
    private Rest5ClientTransport transport;
    private ElasticsearchClient client;
    private SearchIndexService indices;
    private SearchDocumentService documents;
    private SearchDocumentPatchService patches;
    private SearchService search;
    private VectorSearchService vectors;
    private SearchTermQueryService terms;
    private EmbeddingService embeddings;

    @BeforeAll
    void setUp() throws Exception {
        String password = System.getenv("ERP_SEARCH_ES_PASSWORD");
        assertThat(password).isNotBlank();
        alias = "ai_domain_knowledge_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        var properties = new SearchProperties("http://127.0.0.1:9200", "elastic", password, 3000, 5000,
                10, 50, 20, List.of(alias), Map.of(alias, FIELDS));
        var configuration = new SearchConfiguration();
        restClient = configuration.searchRest5Client(properties);
        transport = configuration.searchTransport(restClient);
        client = configuration.elasticsearchClient(transport);
        indices = configuration.searchIndexService(client, restClient, mapper);
        documents = configuration.searchDocumentService(client);
        search = configuration.searchService(client, properties);
        vectors = new VectorSearchService(client, properties);
        patches = new SearchDocumentPatchService(restClient, mapper);
        terms = new SearchTermQueryService(client, properties);
        Path indexDefinition = locateRepoRoot().resolve("docs/plans/domain-rag-v1/index.json");
        String body = Files.readString(indexDefinition, StandardCharsets.UTF_8);
        indices.createIndex(alias, body);
        JsonNode definition = mapper.readTree(body);
        var model = new OllamaEmbeddingModel("http://127.0.0.1:11434", "qwen3-embedding:0.6b", 1024, 30000, mapper);
        embeddings = new SpringAiEmbeddingService(model, "qwen3-embedding:0.6b", 1024, 8);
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

    @Test
    void realEmbeddingReturns1024DimensionsInBatchOrder() {
        List<float[]> result = embeddings.embed(List.of("采购退货会预占库存", "客户销售退货入库增加库存"));
        assertThat(result).hasSize(2);
        assertThat(result.get(0)).hasSize(1024);
        assertThat(result.get(1)).hasSize(1024);
        assertThat(result.get(0)).isNotEqualTo(result.get(1));
    }

    @Test
    void mappingSupportsIkChineseAndVectorSearchAndPartialPatchPreservesVector() {
        List<float[]> vectorsList = embeddings.embed(List.of(
                "采购退货审核后，待退给供应商的货物会预占仓库库存。",
                "客户销售退货在确认入库后增加账面库存。",
                "库存积压可能是因为起订量过大和需求预测偏高。"));
        List<Map<String, Object>> docs = new ArrayList<>();
        for (int index = 0; index < 3; index++) {
            Map<String, Object> document = new LinkedHashMap<>();
            long id = 301L + index;
            document.put("chunkId", id);
            document.put("documentId", 88L);
            document.put("parentId", 301L);
            document.put("content", List.of(
                    "采购退货审核后，待退给供应商的货物会预占仓库库存。",
                    "客户销售退货在确认入库后增加账面库存。",
                    "库存积压可能是因为起订量过大和需求预测偏高。").get(index));
            document.put("contentHash", KnowledgeTextUtils.sha256((String) document.get("content")));
            document.put("domain", "warehouse");
            document.put("status", 1);
            document.put("embeddingModel", "qwen3-embedding:0.6b");
            document.put("embedding", toList(vectorsList.get(index)));
            docs.add(document);
        }
        var write = documents.bulkIndex(alias, Map.of("301", docs.get(0), "302", docs.get(1), "303", docs.get(2)));
        assertThat(write.hasFailures()).isFalse();
        documents.refresh(alias);

        // IK 中文 BM25 命中
        var keyword = search.keywordSearch(KeywordSearchRequest.builder().index(alias).query("采购退货 库存预占")
                .field("content", 1f).topK(5).sourceFields(List.of("chunkId", "content", "parentId")).build(),
                SearchScope.unrestricted(), Map.class);
        assertThat(keyword.hits()).isNotEmpty();
        assertThat(keyword.hits().getFirst().id()).isEqualTo("301");

        // kNN 检索只返回正文，不返回 embedding；显式传入 embedding 也会被剔除
        List<Float> queryVector = new ArrayList<>();
        for (float value : vectorsList.get(1)) {
            queryVector.add(value);
        }
        var vectorResult = vectors.vectorSearch(new VectorSearchRequest(alias, queryVector, 3, 10,
                List.of(Query.of(q -> q.term(t -> t.field("status").value(1)))),
                List.of("chunkId", "content", "parentId", "embedding"), null),
                SearchScope.unrestricted(), Map.class);
        assertThat(vectorResult.hits()).isNotEmpty();
        assertThat(vectorResult.hits().getFirst().id()).isEqualTo("302");
        @SuppressWarnings("unchecked")
        Map<String, Object> source = (Map<String, Object>) vectorResult.hits().getFirst().source();
        assertThat(source.containsKey("embedding")).isFalse();
        assertThat(source).containsKey("content");

        // 批量局部更新 parentId/domain，保留原正文和向量
        Map<String, Object> patchFields = new LinkedHashMap<>();
        patchFields.put("parentId", null);
        patchFields.put("domain", "sales");
        var patchResult = patches.bulkPatch(alias, List.of(new SearchDocumentPatchService.Patch("302", patchFields)),
                true);
        assertThat(patchResult.hasFailures()).isFalse();
        @SuppressWarnings("unchecked")
        Map<String, Object> patched = documents.getDocument(alias, "302", Map.class);
        assertThat(patched.get("domain")).isEqualTo("sales");
        assertThat(patched.get("parentId")).isNull();
        assertThat(patched.get("content")).isEqualTo("客户销售退货在确认入库后增加账面库存。");
        // ES 9 的 dense_vector 不在 _source 返回，通过再次 kNN 检索确认局部更新后向量仍可用。
        var vectorAfterPatch = vectors.vectorSearch(new VectorSearchRequest(alias, queryVector, 3, 10,
                List.of(), List.of("chunkId", "content"), null), SearchScope.unrestricted(), Map.class);
        assertThat(vectorAfterPatch.hits()).isNotEmpty();
        assertThat(vectorAfterPatch.hits().getFirst().id()).isEqualTo("302");

        // term 查询按 documentId 对账可列出全部块
        var listed = terms.searchByTerm(alias, "documentId", 88L, List.of("chunkId", "parentId", "contentHash"),
                100, SearchScope.unrestricted(), Map.class);
        assertThat(listed.hits()).hasSize(3);

        // 授权拒绝返回空；非法向量和非法索引拒绝
        var denied = vectors.vectorSearch(new VectorSearchRequest(alias, queryVector, 3, 10, List.of(), List.of(),
                null), SearchScope.denyAll(), Map.class);
        assertThat(denied.hits()).isEmpty();
        assertThatThrownBy(() -> vectors.vectorSearch(new VectorSearchRequest(alias, List.of(0f, 0f), 3, 10,
                List.of(), List.of(), null), SearchScope.unrestricted(), Map.class))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> vectors.vectorSearch(new VectorSearchRequest("forbidden_index", queryVector, 3, 10,
                List.of(), List.of(), null), SearchScope.unrestricted(), Map.class))
                .isInstanceOf(IllegalArgumentException.class);

        // 旧 BM25 在向量入口异常后仍正常可用
        var keywordAgain = search.keywordSearch(KeywordSearchRequest.builder().index(alias)
                .query("起订量 库存积压").field("content", 1f).topK(5).sourceFields(List.of("chunkId")).build(),
                SearchScope.unrestricted(), Map.class);
        assertThat(keywordAgain.hits()).isNotEmpty();
    }

    private List<Float> toList(float[] vector) {
        List<Float> values = new ArrayList<>(vector.length);
        for (float value : vector) {
            values.add(value);
        }
        return values;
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
