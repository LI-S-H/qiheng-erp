package com.qiheng.erp.ai.capability.knowledge.domain;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.elasticsearch._types.query_dsl.Query;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Request;
import co.elastic.clients.transport.rest5_client.low_level.Response;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.search.SearchService;
import com.qiheng.erp.search.config.SearchConfiguration;
import com.qiheng.erp.search.config.SearchProperties;
import com.qiheng.erp.search.domain.EmbeddingService;
import com.qiheng.erp.search.domain.KnowledgeTextUtils;
import com.qiheng.erp.search.domain.OllamaEmbeddingModel;
import com.qiheng.erp.search.domain.SpringAiEmbeddingService;
import com.qiheng.erp.search.domain.VectorSearchService;
import org.apache.hc.core5.http.ParseException;
import org.apache.hc.core5.http.io.entity.EntityUtils;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;

/** P7 开发首批只读验收：只执行 SELECT/ES 查询/检索，不写 MySQL、ES 或配置文件。 */
@EnabledIfEnvironmentVariable(named = "ERP_DOMAIN_FIRST_BATCH_CHECK", matches = "true")
class DomainFirstBatchReadOnlyIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String ALIAS = "ai_domain_knowledge";
    private static final List<String> FIELDS = List.of("chunkId", "documentId", "parentId", "content",
            "contentHash", "domain", "status", "embeddingModel", "embedding");

    @Test
    void verifyFirstBatchReadOnlyAndRealRecall() throws Exception {
        String dbUrl = System.getenv("ERP_DOMAIN_DEV_DB_URL");
        String dbUser = System.getenv("ERP_DOMAIN_DEV_DB_USERNAME");
        String dbPassword = System.getenv("ERP_DOMAIN_DEV_DB_PASSWORD");
        String esPassword = System.getenv("ERP_SEARCH_ES_PASSWORD");
        assertThat(dbUrl).isNotBlank();
        assertThat(dbUser).isNotBlank();
        assertThat(esPassword).isNotBlank();
        StringBuilder evidence = new StringBuilder();
        evidence.append("# P7 开发首批只读验收\n\n");
        evidence.append("- 只读方式：MySQL SELECT + ES 查询 + 真实模型检索，未执行任何写入、导入、重建或清理。\n");
        List<String> issues = new ArrayList<>();

        try (Connection connection = DriverManager.getConnection(dbUrl, dbUser, dbPassword == null ? "" : dbPassword)) {
            boolean tablesExist;
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT COUNT(*) FROM information_schema.tables WHERE table_schema = DATABASE() "
                            + "AND table_name IN ('ai_domain_document','ai_domain_chunk')")) {
                try (ResultSet rs = ps.executeQuery()) {
                    rs.next();
                    tablesExist = rs.getInt(1) == 2;
                }
            }
            if (!tablesExist) {
                evidence.append("- 首批 MySQL 表尚未就绪：ai_domain_document / ai_domain_chunk 不存在。\n");
                writeEvidence(evidence.toString());
                return;
            }
            List<Map<String, Object>> docs = new ArrayList<>();
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT id, source_key, title, domain, content, content_hash, version, sync_status, status, "
                            + "deleted, embedding_model, chunk_policy FROM ai_domain_document ORDER BY id");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> doc = new LinkedHashMap<>();
                    doc.put("id", rs.getLong("id"));
                    doc.put("sourceKey", rs.getString("source_key"));
                    doc.put("title", rs.getString("title"));
                    doc.put("domain", rs.getString("domain"));
                    doc.put("content", rs.getString("content"));
                    doc.put("contentHash", rs.getString("content_hash"));
                    doc.put("version", rs.getInt("version"));
                    doc.put("syncStatus", rs.getString("sync_status"));
                    doc.put("status", rs.getInt("status"));
                    doc.put("deleted", rs.getInt("deleted"));
                    doc.put("embeddingModel", rs.getString("embedding_model"));
                    doc.put("chunkPolicy", rs.getString("chunk_policy"));
                    docs.add(doc);
                }
            }
            List<Map<String, Object>> chunks = new ArrayList<>();
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT id, document_id, parent_id, title, section_path, content, content_hash, token_count, "
                            + "searchable, sort_order FROM ai_domain_chunk ORDER BY document_id, sort_order, id");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    Map<String, Object> chunk = new LinkedHashMap<>();
                    chunk.put("id", rs.getLong("id"));
                    chunk.put("documentId", rs.getLong("document_id"));
                    chunk.put("parentId", rs.getObject("parent_id") == null ? null : rs.getLong("parent_id"));
                    chunk.put("title", rs.getString("title"));
                    chunk.put("sectionPath", rs.getString("section_path"));
                    chunk.put("content", rs.getString("content"));
                    chunk.put("contentHash", rs.getString("content_hash"));
                    chunk.put("tokenCount", rs.getInt("token_count"));
                    chunk.put("searchable", rs.getInt("searchable"));
                    chunk.put("sortOrder", rs.getInt("sort_order"));
                    chunks.add(chunk);
                }
            }
            Map<Long, Map<String, Object>> docsById = new HashMap<>();
            for (Map<String, Object> doc : docs) {
                docsById.put((Long) doc.get("id"), doc);
            }
            Map<Long, Map<String, Object>> chunksById = new HashMap<>();
            for (Map<String, Object> chunk : chunks) {
                chunksById.put((Long) chunk.get("id"), chunk);
            }
            long searchable = chunks.stream().filter(chunk -> ((Number) chunk.get("searchable")).intValue() == 1)
                    .count();
            long parents = chunks.stream().filter(chunk -> ((Number) chunk.get("searchable")).intValue() == 0)
                    .count();
            int docProblems = 0;
            long readyDocs = docs.stream().filter(doc -> "SUCCESS".equals(doc.get("syncStatus"))
                    && ((Number) doc.get("status")).intValue() == 1
                    && ((Number) doc.get("deleted")).intValue() == 0).count();
            for (Map<String, Object> doc : docs) {
                String content = String.valueOf(doc.get("content"));
                if (!KnowledgeTextUtils.sha256(content).equals(doc.get("contentHash"))) {
                    docProblems++;
                    issues.add("文档 " + doc.get("id") + " content_hash 与正文不一致");
                }
                if (!"SUCCESS".equals(doc.get("syncStatus"))) {
                    issues.add("文档 " + doc.get("sourceKey") + " 同步状态=" + doc.get("syncStatus"));
                }
            }
            for (Map<String, Object> chunk : chunks) {
                long documentId = ((Number) chunk.get("documentId")).longValue();
                Map<String, Object> doc = docsById.get(documentId);
                if (doc == null) {
                    issues.add("块 " + chunk.get("id") + " 没有对应文档");
                    continue;
                }
                if (!KnowledgeTextUtils.sha256(String.valueOf(chunk.get("content"))).equals(chunk.get("contentHash"))) {
                    issues.add("块 " + chunk.get("id") + " content_hash 与正文不一致");
                }
                Object parentId = chunk.get("parentId");
                if (((Number) chunk.get("searchable")).intValue() == 0) {
                    if (parentId != null) {
                        issues.add("父块 " + chunk.get("id") + " 存在嵌套 parent_id");
                    }
                } else if (parentId != null) {
                    Map<String, Object> parent = chunksById.get(((Number) parentId).longValue());
                    if (parent == null) {
                        issues.add("子块 " + chunk.get("id") + " 父块不存在");
                    } else if (((Number) parent.get("documentId")).longValue() != documentId) {
                        issues.add("子块 " + chunk.get("id") + " 跨文档父块");
                    } else if (((Number) parent.get("searchable")).intValue() != 0) {
                        issues.add("子块 " + chunk.get("id") + " 父块不是不可检索父块");
                    }
                }
            }
            if (docs.size() != 30) {
                issues.add("开发首批文档数=" + docs.size() + "（预期 30）");
            }
            evidence.append("- MySQL：文档数=").append(docs.size()).append("，可服务文档=").append(readyDocs)
                    .append("，块总数=").append(chunks.size()).append("（父块=").append(parents)
                    .append("，可检索块=").append(searchable).append("），Hash 不一致文档=").append(docProblems)
                    .append('\n');
            evidence.append("- 父子/Hash 完整性问题：").append(issues.isEmpty() ? "无" : issues).append('\n');

            // ES 只读核对
            var searchProperties = new SearchProperties("http://127.0.0.1:9200", "elastic", esPassword, 3000,
                    10000, 10, 50, 20, List.of(ALIAS), Map.of(ALIAS, FIELDS));
            var configuration = new SearchConfiguration();
            Rest5Client rest5 = configuration.searchRest5Client(searchProperties);
            Rest5ClientTransport transport = configuration.searchTransport(rest5);
            try {
                ElasticsearchClient client = configuration.elasticsearchClient(transport);
                var indices = configuration.searchIndexService(client, rest5, MAPPER);
                List<String> aliasIndices = indices.aliasIndices(ALIAS);
                evidence.append("- ES 别名 ").append(ALIAS).append(" -> ").append(aliasIndices).append('\n');
                if (aliasIndices.isEmpty()) {
                    issues.add("ES 别名不存在或未指向物理索引");
                    evidence.append("- ES 对账结果：别名缺失，无法核对。\n");
                } else {
                    String body = perform(rest5, "POST", "/" + ALIAS + "/_search",
                            "{\"query\":{\"match_all\":{}},\"size\":10000,\"_source\":[\"chunkId\","
                                    + "\"documentId\",\"parentId\",\"content\",\"contentHash\",\"domain\","
                                    + "\"status\",\"embeddingModel\"]}");
                    JsonNode root = MAPPER.readTree(body);
                    JsonNode hits = root.path("hits").path("hits");
                    Map<Long, JsonNode> esById = new HashMap<>();
                    for (JsonNode hit : hits) {
                        JsonNode source = hit.path("_source");
                        long id = source.path("chunkId").asLong();
                        esById.put(id, source);
                        if (!hit.path("_id").asText().equals(String.valueOf(id))) {
                            issues.add("ES 文档 _id 与 chunkId 不一致：" + hit.path("_id").asText());
                        }
                    }
                    long vectorCount = vectorExistsCount(rest5);
                    evidence.append("- ES 实际可检索文档=").append(esById.size()).append("，向量存在文档=")
                            .append(vectorCount).append('\n');
                    if (esById.size() != searchable) {
                        issues.add("ES 数量=" + esById.size() + " 与 MySQL 可检索块=" + searchable + " 不一致");
                    }
                    if (vectorCount != esById.size()) {
                        issues.add("ES 向量存在数=" + vectorCount + " 与文档数=" + esById.size() + " 不一致");
                    }
                    for (Map<String, Object> chunk : chunks) {
                        if (((Number) chunk.get("searchable")).intValue() != 1) {
                            continue;
                        }
                        long id = ((Number) chunk.get("id")).longValue();
                        JsonNode actual = esById.get(id);
                        if (actual == null) {
                            issues.add("ES 缺失可检索块 " + id);
                            continue;
                        }
                        Map<String, Object> doc = docsById.get(((Number) chunk.get("documentId")).longValue());
                        if (actual.path("documentId").asLong() != ((Number) chunk.get("documentId")).longValue()
                                || !ObjectsEqual(actual.path("parentId").isNull() ? null
                                        : actual.path("parentId").asLong(), chunk.get("parentId"))
                                || !actual.path("contentHash").asText().equals(chunk.get("contentHash"))
                                || !actual.path("content").asText().equals(chunk.get("content"))
                                || !actual.path("domain").asText().equals(doc.get("domain"))
                                || actual.path("status").asInt() != 1
                                || !actual.path("embeddingModel").asText().equals(doc.get("embeddingModel"))) {
                            issues.add("ES 块 " + id + " 字段与 MySQL 不一致");
                        }
                    }
                    Set<Long> mysqlIds = new HashSet<>();
                    for (Map<String, Object> chunk : chunks) {
                        if (((Number) chunk.get("searchable")).intValue() == 1) {
                            mysqlIds.add(((Number) chunk.get("id")).longValue());
                        }
                    }
                    for (Long esId : esById.keySet()) {
                        if (!mysqlIds.contains(esId)) {
                            issues.add("ES 存在多余块 " + esId);
                        }
                    }
                }
                // 真实检索只读验收
                var properties = new AiDomainKnowledgeProperties(true, ALIAS,
                        new AiDomainKnowledgeProperties.Embedding("qwen3-embedding:0.6b", 1024, 8,
                                "http://127.0.0.1:11434", 60000),
                        null, null,
                        new AiDomainKnowledgeProperties.Retrieval(15, 100, 15000),
                        new AiDomainKnowledgeProperties.Fusion(5, 0.2, 0.3, 0.2, 0.3, 0.4, 0.60),
                        new AiDomainKnowledgeProperties.Llm("qwen3.5:2b-erp-10k", 10240, false, 0,
                                "http://127.0.0.1:11434", 60000, 1024),
                        new AiDomainKnowledgeProperties.Rerank(15, 8500, 1024, 716, 1), null, null, null);
                var searchService = configuration.searchService(client, searchProperties);
                var vectorService = new VectorSearchService(client, searchProperties);
                EmbeddingService embeddingService = new SpringAiEmbeddingService(
                        new OllamaEmbeddingModel("http://127.0.0.1:11434", "qwen3-embedding:0.6b", 1024, 60000,
                                MAPPER), "qwen3-embedding:0.6b", 1024, 8);
                var rewriter = new DomainQueryRewriter(properties, MAPPER);
                var rerank = new DomainRerankService(properties, MAPPER);
                var retrieval = new DomainRetrievalService(properties, searchService, vectorService,
                        embeddingService, rerank);
                evidence.append("\n## 真实检索抽样\n");
                if (!aliasIndices.isEmpty() && esByIdCount(rest5) > 0) {
                    recordQuestion(evidence, "仓库还压着很多货，为什么采购还一直补", rewriter,
                            retrieval, docsById, List.of(), true);
                    recordQuestion(evidence, "供应商这边呢？", rewriter, retrieval, docsById,
                            List.of(new com.qiheng.erp.ai.capability.knowledge.common.model.ConversationTurn(
                                    "为什么仓库里这么多货一直卖不掉？", "可以从需求和采购两端检查积压。")), true);
                    recordQuestion(evidence, "给供货商退的货怎么还占库存", rewriter, retrieval, docsById,
                            List.of(), false);
                    var skip = rewriter.rewrite("查昨天销售额", List.of(), List.of(), false);
                    evidence.append("- 纯取数“查昨天销售额”：needRetrieval=").append(skip.needRetrieval())
                            .append("，rewrittenQuery=").append(skip.rewrittenQuery())
                            .append("，degraded=").append(skip.degraded()).append('\n');
                }
            } finally {
                transport.close();
                rest5.close();
            }
        }
        writeEvidence(evidence.toString());
        assertThat(issues).as("首批只读核对问题：%s", issues).isEmpty();
    }

    private void recordQuestion(StringBuilder evidence, String question, DomainQueryRewriter rewriter,
                                DomainRetrievalService retrieval, Map<Long, Map<String, Object>> docsById,
                                List<com.qiheng.erp.ai.capability.knowledge.common.model.ConversationTurn> history,
                                boolean force) {
        var decision = rewriter.rewrite(question, history, List.of(), force);
        evidence.append("- 问题：").append(question).append("；needRetrieval=").append(decision.needRetrieval())
                .append("；degraded=").append(decision.degraded()).append("；rewrittenQuery=")
                .append(decision.rewrittenQuery()).append('\n');
        var result = retrieval.retrieve(decision, question, "user_turn", Set.of(), history.size(), 0);
        evidence.append("  - 路由失败数=").append(result.trace().routes().stream()
                .filter(DomainRetrievalTrace.RouteTrace::failed).count())
                .append("，候选=").append(result.trace().candidates().size())
                .append("，通过=").append(result.passedIds()).append("，重命中=").append(result.rehitIds())
                .append("，rerankAllFailed=").append(result.rerankAllFailed()).append('\n');
        for (DomainRetrievedCandidate candidate : result.passedCandidates()) {
            Map<String, Object> doc = docsById.get(candidate.documentId());
            evidence.append("  - 命中 id=").append(candidate.id()).append(" 文档=")
                    .append(doc == null ? candidate.documentId() : doc.get("sourceKey"))
                    .append(" 标题=").append(doc == null ? "" : doc.get("title"))
                    .append(" 模型分=").append(candidate.modelScore()).append(" 综合分=")
                    .append(candidate.finalScore()).append(" 内容摘要=")
                    .append(candidate.content().replaceAll("\\s+", " ").substring(0,
                            Math.min(60, candidate.content().length()))).append('\n');
        }
    }

    private long esByIdCount(Rest5Client client) throws Exception {
        String body = perform(client, "POST", "/" + ALIAS + "/_count", "{}");
        return MAPPER.readTree(body).path("count").asLong();
    }

    private long vectorExistsCount(Rest5Client client) throws Exception {
        String body = perform(client, "POST", "/" + ALIAS + "/_count",
                "{\"query\":{\"exists\":{\"field\":\"embedding\"}}}");
        return MAPPER.readTree(body).path("count").asLong();
    }

    private String perform(Rest5Client client, String method, String path, String body) throws Exception {
        Request request = new Request(method, path);
        request.setJsonEntity(body);
        Response response = client.performRequest(request);
        if (response.getStatusCode() >= 300) {
            throw new IllegalStateException("ES 查询失败 status=" + response.getStatusCode());
        }
        try {
            return EntityUtils.toString(response.getEntity(), StandardCharsets.UTF_8);
        } catch (java.io.IOException | ParseException error) {
            throw new IllegalStateException(error);
        }
    }

    private static boolean ObjectsEqual(Object left, Object right) {
        if (left == null || right == null) {
            return left == right;
        }
        if (left instanceof Number a && right instanceof Number b) {
            return a.longValue() == b.longValue();
        }
        return left.equals(right);
    }

    private void writeEvidence(String text) throws Exception {
        Path current = Path.of("").toAbsolutePath();
        for (int depth = 0; depth < 6 && current != null; depth++) {
            Path dir = current.resolve("docs/testing/evidence/2026-12-29-domain-rag-v1");
            if (Files.isDirectory(dir)) {
                Files.writeString(dir.resolve("p7-first-batch-readonly.md"), text, StandardCharsets.UTF_8);
                return;
            }
            current = current.getParent();
        }
    }
}
