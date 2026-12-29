package com.qiheng.erp.ai.capability.knowledge.domain;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiDomainChunk;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiDomainDocument;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainChunkMapper;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiDomainDocumentMapper;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchIndexService;
import com.qiheng.erp.search.config.SearchConfiguration;
import com.qiheng.erp.search.config.SearchProperties;
import com.qiheng.erp.search.domain.EmbeddingService;
import com.qiheng.erp.search.domain.SearchDocumentPatchService;
import com.qiheng.erp.search.domain.SearchTermQueryService;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.beans.factory.support.DefaultListableBeanFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyBoolean;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * P3 真实 MySQL + 真实 ES 隔离集成测试；每个测试类创建随机测试库和随机别名索引，结束后清理。
 * 需要环境变量 ERP_DOMAIN_REAL_IT=true、ERP_SEARCH_ES_PASSWORD、ERP_DOMAIN_IT_URL/USERNAME/PASSWORD。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "ERP_DOMAIN_REAL_IT", matches = "true")
class DomainDocumentSyncIT {

    private static final List<String> FIELDS = List.of("chunkId", "documentId", "parentId", "content",
            "contentHash", "domain", "status", "embeddingModel", "embedding");

    private final ObjectMapper mapper = new ObjectMapper();
    private String database;
    private String alias;
    private String serverUrl;
    private String dbUser;
    private String dbPassword;
    private String dbQuery;
    private DriverManagerDataSource dataSource;
    private AiDomainDocumentMapper documentMapper;
    private AiDomainChunkMapper chunkMapper;
    private Rest5Client restClient;
    private Rest5ClientTransport transport;
    private SearchIndexService indices;
    private SearchDocumentService documents;
    private SearchDocumentPatchService patches;
    private SearchTermQueryService terms;
    private DeterministicEmbeddingService embeddings;
    private DomainIndexService indexService;
    private DomainDocumentService documentService;
    private AiDomainKnowledgeProperties properties;

    @BeforeAll
    void setUp() throws Exception {
        serverUrl = System.getenv("ERP_DOMAIN_IT_URL");
        dbUser = System.getenv("ERP_DOMAIN_IT_USERNAME");
        dbPassword = System.getenv("ERP_DOMAIN_IT_PASSWORD");
        String esPassword = System.getenv("ERP_SEARCH_ES_PASSWORD");
        assertThat(serverUrl).isNotBlank();
        assertThat(dbUser).isNotBlank();
        assertThat(dbPassword).isNotBlank();
        assertThat(esPassword).isNotBlank();
        String withoutDb = serverUrl.replaceFirst("/[^/?]+(\\?|$)", "/$1");
        String query = serverUrl.contains("?") ? serverUrl.substring(serverUrl.indexOf('?')) : "";
        dbQuery = query;
        String base = withoutDb.substring(0, withoutDb.indexOf('?')) + query;
        database = "erp_domain_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection connection = DriverManager.getConnection(base, dbUser, dbPassword);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE `" + database + "` CHARACTER SET utf8mb4");
        }
        String dbUrl = "jdbc:mysql://" + hostOf(serverUrl) + "/" + database + query;
        dataSource = new DriverManagerDataSource(dbUrl, dbUser, dbPassword);
        createTables();
        var factoryBean = new SqlSessionFactoryBean();
        factoryBean.setDataSource(dataSource);
        factoryBean.setTransactionFactory(new SpringManagedTransactionFactory());
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AiDomainDocumentMapper.class);
        configuration.addMapper(AiDomainChunkMapper.class);
        factoryBean.setConfiguration(configuration);
        SqlSessionFactory factory = factoryBean.getObject();
        SqlSessionTemplate template = new SqlSessionTemplate(factory);
        documentMapper = template.getMapper(AiDomainDocumentMapper.class);
        chunkMapper = template.getMapper(AiDomainChunkMapper.class);
        DataSourceTransactionManager transactionManager = new DataSourceTransactionManager(dataSource);

        alias = "ai_domain_sync_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        properties = new AiDomainKnowledgeProperties(true, alias,
                new AiDomainKnowledgeProperties.Embedding("test-embedding", 1024, 8, "http://127.0.0.1:11434", 5000),
                null, null, null, null,
                new AiDomainKnowledgeProperties.Llm("qwen3.5:2b-erp-10k", 10240, false, 0,
                        "http://127.0.0.1:11434", 5000, 1024),
                null, null, null, new AiDomainKnowledgeProperties.Sync(1));
        var searchProperties = new SearchProperties("http://127.0.0.1:9200", "elastic", esPassword, 3000, 5000,
                10, 50, 20, List.of(alias), Map.of(alias, FIELDS));
        var searchConfiguration = new SearchConfiguration();
        restClient = searchConfiguration.searchRest5Client(searchProperties);
        transport = searchConfiguration.searchTransport(restClient);
        ElasticsearchClient client = searchConfiguration.elasticsearchClient(transport);
        indices = searchConfiguration.searchIndexService(client, restClient, mapper);
        documents = searchConfiguration.searchDocumentService(client);
        patches = new SearchDocumentPatchService(restClient, mapper);
        terms = new SearchTermQueryService(client, searchProperties);
        embeddings = new DeterministicEmbeddingService("test-embedding", 1024);
        indexService = new DomainIndexService(properties, documentMapper, chunkMapper, indices, documents,
                patches, terms, embeddings, mapper);
        documentService = new DomainDocumentService(properties, documentMapper, chunkMapper, indexService,
                new DefaultListableBeanFactory().getBeanProvider(org.redisson.api.RedissonClient.class),
                transactionManager);
        assertThat(documentService.initializeIndex().success()).isTrue();
    }

    @AfterAll
    void tearDown() throws Exception {
        try {
            if (indices != null) {
                for (String physical : indices.aliasIndices(alias + "_previous")) {
                    indices.deleteIndex(physical);
                }
                for (String physical : indices.aliasIndices(alias)) {
                    indices.deleteIndex(physical);
                }
            }
        } finally {
            if (transport != null) {
                transport.close();
            }
            if (restClient != null) {
                restClient.close();
            }
            if (database != null) {
                try (Connection connection = DriverManager.getConnection(
                        "jdbc:mysql://" + hostOf(serverUrl) + "/?" + dbQuery.substring(1), dbUser, dbPassword);
                     Statement statement = connection.createStatement()) {
                    statement.execute("DROP DATABASE IF EXISTS `" + database + "`");
                } catch (Exception ignored) {
                    // 隔离测试库清理失败不覆盖测试结果。
                }
            }
        }
    }

    @Test
    void importSkipUpdateMoveParentChangeDeleteDisableEnableAndReconcile() throws Exception {
        String docKey = "01-warehouse.md";
        String direct = "直属说明".repeat(120);
        String cause = "形成原因".repeat(90);
        String strategy = "处理策略".repeat(90);
        String content = "# 文档\n\n## 库存积压管理\n\n" + direct + "\n\n### 形成原因\n\n" + cause
                + "\n\n### 处理策略\n\n" + strategy + "\n";
        var first = documentService.importDocument(new DomainDocumentService.DomainDocumentInput(
                docKey, "库存积压管理", "warehouse", content));
        assertThat(first.success()).isTrue();
        assertThat(first.skipped()).isFalse();
        assertThat(first.version()).isEqualTo(1);
        AiDomainDocument row = documentMapper.selectBySourceKey(docKey);
        assertThat(row.getSyncStatus()).isEqualTo("SUCCESS");
        assertThat(row.getContentHash()).isEqualTo(com.qiheng.erp.search.domain.KnowledgeTextUtils.sha256(content));
        List<AiDomainChunk> chunks = chunkMapper.selectByDocumentId(row.getId());
        assertThat(chunks).anyMatch(chunk -> chunk.getSearchable() == 0);
        long parentId = chunks.stream().filter(chunk -> chunk.getSearchable() == 0).findFirst().orElseThrow().getId();
        assertThat(chunks.stream().filter(chunk -> chunk.getSearchable() == 1))
                .allMatch(chunk -> parentId == chunk.getParentId());
        long esCount = terms.searchByTerm(alias, "documentId", row.getId(), List.of("chunkId"), 100,
                com.qiheng.erp.search.SearchScope.unrestricted(), Map.class).hits().size();
        assertThat(esCount).isEqualTo(chunks.stream().filter(chunk -> chunk.getSearchable() == 1).count());
        assertThat(indexService.reconcileDocument(row.getId()).clean()).isTrue();

        // 无变动重入：跳过重切，不提升版本
        var second = documentService.importDocument(new DomainDocumentService.DomainDocumentInput(
                docKey, "库存积压管理", "warehouse", content));
        assertThat(second.success()).isTrue();
        assertThat(second.skipped()).isTrue();
        assertThat(documentMapper.selectBySourceKey(docKey).getVersion()).isEqualTo(1);

        // 修改一处正文：旧块删除、新块新增、版本提升；其余块 ID 保留
        Map<Long, String> beforeHashes = new java.util.HashMap<>();
        for (AiDomainChunk chunk : chunks) {
            beforeHashes.put(chunk.getId(), chunk.getContentHash());
        }
        String changed = "# 文档\n\n## 库存积压管理\n\n" + direct + "\n\n### 形成原因\n\n" + cause
                + "\n\n### 处理策略\n\n" + strategy.replace("处理策略", "策略微调") + "\n";
        var third = documentService.importDocument(new DomainDocumentService.DomainDocumentInput(
                docKey, "库存积压管理", "warehouse", changed));
        assertThat(third.success()).isTrue();
        assertThat(third.version()).isEqualTo(2);
        List<AiDomainChunk> afterChange = chunkMapper.selectByDocumentId(row.getId());
        assertThat(afterChange).hasSize(chunks.size());
        long retained = afterChange.stream().filter(chunk -> beforeHashes.containsKey(chunk.getId())).count();
        assertThat(retained).isGreaterThanOrEqualTo(2);
        assertThat(indexService.reconcileDocument(row.getId()).clean()).isTrue();

        // 修改父块正文但保留子块正文：父 ID 变化，子块保留 ID 并更新 parentId
        long keptChildId = afterChange.stream()
                .filter(chunk -> chunk.getSearchable() == 1 && chunk.getTitle().equals("形成原因"))
                .findFirst().orElseThrow().getId();
        String parentChanged = "# 文档\n\n## 库存积压管理\n\n" + "新的直属说明".repeat(120)
                + "\n\n### 形成原因\n\n" + cause + "\n\n### 处理策略\n\n"
                + strategy.replace("处理策略", "策略微调") + "\n";
        var fourth = documentService.importDocument(new DomainDocumentService.DomainDocumentInput(
                docKey, "库存积压管理", "warehouse", parentChanged));
        assertThat(fourth.success()).isTrue();
        assertThat(fourth.version()).isEqualTo(3);
        List<AiDomainChunk> afterParent = chunkMapper.selectByDocumentId(row.getId());
        AiDomainChunk kept = afterParent.stream().filter(chunk -> chunk.getId() == keptChildId).findFirst()
                .orElseThrow();
        assertThat(kept.getParentId()).isPositive();
        assertThat(afterParent.stream().noneMatch(chunk -> chunk.getId() == parentId)).isTrue();
        assertThat(indexService.reconcileDocument(row.getId()).clean()).isTrue();

        // 位置移动：交换两个短主题顺序，同正文保留 ID，仅顺序/路径元数据变化
        String moveV1 = "# 文档\n\n## 主题甲\n\n甲的正文内容。\n\n## 主题乙\n\n乙的正文内容。\n";
        String moveV2 = "# 文档\n\n## 主题乙\n\n乙的正文内容。\n\n## 主题甲\n\n甲的正文内容。\n";
        var move1 = documentService.importDocument(new DomainDocumentService.DomainDocumentInput(
                "02-move.md", "移动测试", "warehouse", moveV1));
        assertThat(move1.success()).isTrue();
        Map<String, Long> moveIds = new java.util.HashMap<>();
        for (AiDomainChunk chunk : chunkMapper.selectByDocumentId(move1.documentId())) {
            moveIds.put(chunk.getContentHash(), chunk.getId());
        }
        var move2 = documentService.importDocument(new DomainDocumentService.DomainDocumentInput(
                "02-move.md", "移动测试", "warehouse", moveV2));
        assertThat(move2.success()).isTrue();
        for (AiDomainChunk chunk : chunkMapper.selectByDocumentId(move2.documentId())) {
            assertThat(chunk.getId()).isEqualTo(moveIds.get(chunk.getContentHash()));
        }
        assertThat(indexService.reconcileDocument(move2.documentId()).clean()).isTrue();

        // 删除一节：对应块从 MySQL 与 ES 删除
        String shortened = "# 文档\n\n## 库存积压管理\n\n" + "新的直属说明".repeat(120)
                + "\n\n### 形成原因\n\n" + cause + "\n";
        var fifth = documentService.importDocument(new DomainDocumentService.DomainDocumentInput(
                docKey, "库存积压管理", "warehouse", shortened));
        assertThat(fifth.success()).isTrue();
        assertThat(chunkMapper.selectByDocumentId(row.getId()).stream()
                .anyMatch(chunk -> chunk.getTitle().equals("处理策略"))).isFalse();
        assertThat(indexService.reconcileDocument(row.getId()).clean()).isTrue();

        // 整篇停用清空 ES，MySQL 保留；重新启用从 MySQL 恢复
        var disabled = documentService.setEnabled(docKey, false);
        assertThat(disabled.success()).isTrue();
        // 已停用且同步成功的文档不应持续进入重试候选，避免无限循环清理 ES。
        assertThat(documentService.retryFailed(100)).noneMatch(report -> report.documentId().equals(row.getId()));
        assertThat(terms.searchByTerm(alias, "documentId", row.getId(), List.of("chunkId"), 100,
                com.qiheng.erp.search.SearchScope.unrestricted(), Map.class).hits()).isEmpty();
        assertThat(chunkMapper.selectByDocumentId(row.getId())).isNotEmpty();
        assertThat(indexService.reconcileDocument(row.getId()).clean()).isTrue();
        var enabled = documentService.setEnabled(docKey, true);
        assertThat(enabled.success()).isTrue();
        assertThat(terms.searchByTerm(alias, "documentId", row.getId(), List.of("chunkId"), 100,
                com.qiheng.erp.search.SearchScope.unrestricted(), Map.class).hits()).isNotEmpty();
        assertThat(indexService.reconcileDocument(row.getId()).clean()).isTrue();

        // 逻辑删除清空 ES
        var deleted = documentService.deleteDocument(docKey);
        assertThat(deleted.success()).isTrue();
        assertThat(terms.searchByTerm(alias, "documentId", row.getId(), List.of("chunkId"), 100,
                com.qiheng.erp.search.SearchScope.unrestricted(), Map.class).hits()).isEmpty();
        assertThat(indexService.reconcileDocument(row.getId()).clean()).isTrue();
        assertThat(documentService.reconcileReadOnly()).allMatch(DomainReconcileReport::clean);
    }

    @Test
    void bulkFailureMarksFailedAndRetryRecoversAndStalePendingRecovers() throws Exception {
        String content = "# 文档\n\n## 失败重试\n\n失败重试正文内容。\n";
        // 模拟 Bulk 写入失败：使用 mock SearchDocumentService 返回单项失败
        SearchDocumentService failing = mock(SearchDocumentService.class);
        when(failing.bulkIndex(anyString(), anyList(), anyBoolean())).thenReturn(
                new SearchDocumentService.BulkResult(1,
                        List.of(new SearchDocumentService.BulkFailure("unknown", "simulated partial failure"))));
        DomainIndexService failingIndex = new DomainIndexService(properties, documentMapper, chunkMapper,
                indices, failing, patches, terms, embeddings, mapper);
        DataSourceTransactionManager tx = new DataSourceTransactionManager(dataSource);
        DomainDocumentService failingService = new DomainDocumentService(properties, documentMapper, chunkMapper,
                failingIndex, new DefaultListableBeanFactory().getBeanProvider(org.redisson.api.RedissonClient.class),
                tx);
        var failed = failingService.importDocument(new DomainDocumentService.DomainDocumentInput(
                "03-fail.md", "失败文档", "warehouse", content));
        assertThat(failed.success()).isFalse();
        AiDomainDocument row = documentMapper.selectBySourceKey("03-fail.md");
        assertThat(row.getSyncStatus()).isEqualTo("FAILED");
        assertThat(row.getSyncError()).isNotBlank();
        // 使用正常服务重试，按 MySQL 与 ES 差集恢复并清空错误
        List<DomainSyncReport> retried = documentService.retryFailed(10);
        assertThat(retried).anyMatch(report -> report.documentId().equals(row.getId()) && report.success());
        assertThat(documentMapper.selectBySourceKey("03-fail.md").getSyncStatus()).isEqualTo("SUCCESS");
        assertThat(indexService.reconcileDocument(row.getId()).clean()).isTrue();

        // 模拟进程中断留下的超时 PENDING
        var imported = documentService.importDocument(new DomainDocumentService.DomainDocumentInput(
                "04-pending.md", "中断恢复", "warehouse", "# 文档\n\n## 中断恢复\n\n进程中断恢复正文。\n"));
        assertThat(imported.success()).isTrue();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE ai_domain_document SET sync_status='PENDING', updated_at = DATE_SUB(NOW(), INTERVAL 1 HOUR) "
                             + "WHERE id = ?")) {
            statement.setLong(1, imported.documentId());
            statement.executeUpdate();
        }
        List<DomainSyncReport> recovered = documentService.retryFailed(10);
        assertThat(recovered).anyMatch(report -> report.documentId().equals(imported.documentId())
                && report.success());
        assertThat(documentMapper.selectAnyById(imported.documentId()).getSyncStatus()).isEqualTo("SUCCESS");
        assertThat(indexService.reconcileDocument(imported.documentId()).clean()).isTrue();
    }

    @Test
    void outOfOrderPublishAndExtraEsDocumentAreDetectedAndRepairedAndRebuildKeepsOldIndex() {
        var imported = documentService.importDocument(new DomainDocumentService.DomainDocumentInput(
                "05-race.md", "版本测试", "warehouse", "# 文档\n\n## 版本测试\n\n版本变化前正文。\n"));
        assertThat(imported.success()).isTrue();
        long documentId = imported.documentId();
        int oldVersion = imported.version();
        var updated = documentService.importDocument(new DomainDocumentService.DomainDocumentInput(
                "05-race.md", "版本测试", "warehouse", "# 文档\n\n## 版本测试\n\n版本变化后正文。\n"));
        assertThat(updated.success()).isTrue();
        assertThat(updated.version()).isEqualTo(oldVersion + 1);
        // 旧任务版本条件写回被拒绝，不覆盖新状态
        DomainSyncReport stale = indexService.syncDocument(documentId, oldVersion);
        assertThat(stale.success()).isFalse();
        assertThat(documentMapper.selectAnyById(documentId).getSyncStatus()).isEqualTo("SUCCESS");

        // 人为制造 ES 残留，只读对账发现，正常同步修复
        long chunkId = chunkMapper.selectByDocumentId(documentId).stream()
                .filter(chunk -> chunk.getSearchable() == 1).findFirst().orElseThrow().getId();
        Map<String, Object> extra = new java.util.LinkedHashMap<>();
        extra.put("chunkId", 999999L);
        extra.put("documentId", documentId);
        extra.put("parentId", null);
        extra.put("content", "残留内容");
        extra.put("contentHash", com.qiheng.erp.search.domain.KnowledgeTextUtils.sha256("残留内容"));
        extra.put("domain", "warehouse");
        extra.put("status", 1);
        extra.put("embeddingModel", "test-embedding");
        // 额外文档需要向量字段；这里只验证 reconcile 能识别多余文档，使用真实向量
        List<float[]> vector = embeddings.embed(List.of("残留内容"));
        List<Float> floats = new ArrayList<>();
        for (float value : vector.getFirst()) {
            floats.add(value);
        }
        extra.put("embedding", floats);
        documents.indexDocument(alias, "999999", extra);
        documents.refresh(alias);
        DomainReconcileReport dirty = indexService.reconcileDocument(documentId);
        assertThat(dirty.clean()).isFalse();
        assertThat(dirty.extraIds()).contains(999999L);
        DomainSyncReport repaired = indexService.syncDocument(documentId,
                documentMapper.selectAnyById(documentId).getVersion());
        assertThat(repaired.success()).isTrue();
        assertThat(indexService.reconcileDocument(documentId).clean()).isTrue();

        // 重建使用新物理索引并保留旧索引作为回退入口
        List<String> before = indices.aliasIndices(alias);
        DomainSyncReport rebuilt = indexService.rebuildAll();
        assertThat(rebuilt.success()).isTrue();
        List<String> after = indices.aliasIndices(alias);
        assertThat(indices.aliasIndices(alias + "_previous")).containsExactlyElementsOf(before);
        assertThat(after).isNotEmpty().doesNotContainAnyElementsOf(before);
        assertThat(rebuilt.oldIndices()).containsAll(before);
        assertThat(indices.indexExists(before.getFirst())).isTrue();
        assertThat(indexService.reconcileDocument(documentId).clean()).isTrue();
        assertThat(indexService.rebuildAll().success()).isTrue();
        assertThat(indices.aliasIndices(alias + "_previous")).containsExactlyElementsOf(after);
        assertThat(indices.aliasIndices(alias)).doesNotContainAnyElementsOf(after);
        var metadata = indices.indexMetadata(alias + "_v");
        assertThat(metadata.path(before.getFirst()).path("aliases").isEmpty()).isTrue();
        // 测试使用 UUID 独占前缀，验证清理幂等并保护当前、回滚两个别名。
        var cleanup = new DomainIndexCleanupJob(indexService, indices, 1);
        cleanup.clean();
        cleanup.clean();
        assertThat(indices.indexExists(before.getFirst())).isFalse();
        assertThat(indices.aliasIndices(alias + "_previous")).containsExactlyElementsOf(after);
        assertThat(indexService.reconcileDocument(documentId).clean()).isTrue();
        // 重建后 ES 中有正文块，核对数量为可检索块数
        long expected = chunkMapper.selectByDocumentId(documentId).stream()
                .filter(chunk -> chunk.getSearchable() == 1).count();
        assertThat(terms.searchByTerm(alias, "documentId", documentId, List.of("chunkId"), 100,
                com.qiheng.erp.search.SearchScope.unrestricted(), Map.class).hits().size()).isEqualTo(expected);
    }

    @Test
    void s13TwoRebuildsCleanupProtectsForeignUnmanagedRecentAndIsIdempotent() throws Exception {
        var imported = documentService.importDocument(new DomainDocumentService.DomainDocumentInput(
                "80-cleanup.md", "清理测试", "warehouse", "# 清理测试\n\n## 清理章节\n\n清理测试正文。\n"));
        assertThat(imported.success()).isTrue();
        List<String> before = indices.aliasIndices(alias);
        assertThat(before).hasSize(1);
        var firstRebuild = indexService.rebuildAll();
        assertThat(firstRebuild.success()).isTrue();
        List<String> after1 = indices.aliasIndices(alias);
        assertThat(after1).hasSize(1).doesNotContainAnyElementsOf(before);
        assertThat(indices.aliasIndices(alias + "_previous")).containsExactlyElementsOf(before);
        var secondRebuild = indexService.rebuildAll();
        assertThat(secondRebuild.success()).isTrue();
        List<String> after2 = indices.aliasIndices(alias);
        assertThat(after2).hasSize(1).doesNotContainAnyElementsOf(after1);
        assertThat(indices.aliasIndices(alias + "_previous")).containsExactlyElementsOf(after1);

        String foreign = alias + "_v990001";
        String unmanaged = alias + "_v990002";
        String recent = alias + "_v990003";
        String foreignAlias = "v2_foreign_" + UUID.randomUUID().toString().replace("-", "").substring(0, 10);
        try {
            indices.createIndex(foreign, DomainIndexSchema.DEFINITION);
            indices.switchAlias(foreignAlias, foreign, List.of());
            var unmanagedNode = mapper.readTree(DomainIndexSchema.DEFINITION);
            ((com.fasterxml.jackson.databind.node.ObjectNode) unmanagedNode.get("mappings")).remove("_meta");
            indices.createIndex(unmanaged, mapper.writeValueAsString(unmanagedNode));
            indices.createIndex(recent, DomainIndexSchema.DEFINITION);

            // 两小时保护期内（以及被其他别名引用、未标记索引）全部保留。
            var protective = new DomainIndexCleanupJob(indexService, indices, 7200000);
            protective.clean();
            protective.clean();
            assertThat(indices.indexExists(foreign)).isTrue();
            assertThat(indices.indexExists(unmanaged)).isTrue();
            assertThat(indices.indexExists(recent)).isTrue();
            assertThat(indices.aliasIndices(foreignAlias)).containsExactly(foreign);
            assertThat(indices.aliasIndices(alias)).containsExactlyElementsOf(after2);
            assertThat(indices.aliasIndices(alias + "_previous")).containsExactlyElementsOf(after1);

            Thread.sleep(5);
            var cleanup = new DomainIndexCleanupJob(indexService, indices, 1);
            cleanup.clean();
            cleanup.clean();
            // 第二轮重建后脱离所有别名的旧 current 与已过 1ms 保护期的 recent 被清理；
            // 被其他别名引用、未标记索引以及 current/previous 保持不变。
            assertThat(indices.indexExists(before.getFirst())).isFalse();
            assertThat(indices.indexExists(recent)).isFalse();
            assertThat(indices.indexExists(foreign)).isTrue();
            assertThat(indices.indexExists(unmanaged)).isTrue();
            assertThat(indices.aliasIndices(foreignAlias)).containsExactly(foreign);
            assertThat(indices.aliasIndices(alias)).containsExactlyElementsOf(after2);
            assertThat(indices.aliasIndices(alias + "_previous")).containsExactlyElementsOf(after1);
            assertThat(indexService.reconcileDocument(imported.documentId()).clean()).isTrue();
        } finally {
            for (String name : List.of(foreign, unmanaged, recent)) {
                try {
                    indices.deleteIndex(name);
                } catch (RuntimeException ignored) {
                    // 隔离测试索引清理失败不覆盖主断言。
                }
            }
        }
    }

    @Test
    void s15DuplicateParagraphsMultiLevelOrderEditDeleteReimportReusesVectors() throws Exception {
        String duplicate = "重复段落正文，包含相同文字。";
        String base = "# 重复文档\n\n## 主题甲\n\n### 子甲\n\n" + duplicate
                + "\n\n### 子乙\n\n子乙唯一正文。\n\n## 主题乙\n\n### 子丙\n\n" + duplicate
                + "\n\n### 子丁\n\n子丁正文。\n";
        var first = documentService.importDocument(new DomainDocumentService.DomainDocumentInput(
                "91-duplicate.md", "重复段落测试", "warehouse", base));
        assertThat(first.success()).isTrue();
        AiDomainDocument row = documentMapper.selectBySourceKey("91-duplicate.md");
        assertDuplicateDocument(row.getId(), duplicate, 2);
        assertThat(embeddings.embeddedCount(duplicate)).isEqualTo(2);
        assertThat(indexService.reconcileDocument(row.getId()).clean()).isTrue();

        var noChange = documentService.importDocument(new DomainDocumentService.DomainDocumentInput(
                "91-duplicate.md", "重复段落测试", "warehouse", base));
        assertThat(noChange.success()).isTrue();
        assertThat(noChange.skipped()).isTrue();
        assertThat(embeddings.embeddedCount(duplicate)).isEqualTo(2);

        String reordered = "# 重复文档\n\n## 主题乙\n\n### 子丙\n\n" + duplicate
                + "\n\n### 子丁\n\n子丁正文。\n\n## 主题甲\n\n### 子甲\n\n" + duplicate
                + "\n\n### 子乙\n\n子乙唯一正文。\n";
        var moved = documentService.importDocument(new DomainDocumentService.DomainDocumentInput(
                "91-duplicate.md", "重复段落测试", "warehouse", reordered));
        assertThat(moved.success()).isTrue();
        assertThat(moved.version()).isEqualTo(2);
        assertDuplicateDocument(row.getId(), duplicate, 2);
        // 子块正文与重复段落未变，不重新向量化。
        assertThat(embeddings.embeddedCount(duplicate)).isEqualTo(2);
        assertThat(embeddings.embeddedCount("子乙唯一正文。")).isEqualTo(1);
        assertThat(indexService.reconcileDocument(row.getId()).clean()).isTrue();

        String edited = reordered.replace("子乙唯一正文。", "子乙修改后的正文。");
        var editReport = documentService.importDocument(new DomainDocumentService.DomainDocumentInput(
                "91-duplicate.md", "重复段落测试", "warehouse", edited));
        assertThat(editReport.success()).isTrue();
        assertThat(editReport.version()).isEqualTo(3);
        assertThat(embeddings.embeddedCount("子乙修改后的正文。")).isEqualTo(1);
        assertThat(embeddings.embeddedCount(duplicate)).isEqualTo(2);
        assertDuplicateDocument(row.getId(), duplicate, 2);
        assertThat(chunkMapper.selectByDocumentId(row.getId())).noneMatch(chunk ->
                chunk.getContent().contains("子乙唯一正文。"));
        assertThat(indexService.reconcileDocument(row.getId()).clean()).isTrue();

        String deleted = "# 重复文档\n\n## 主题甲\n\n### 子甲\n\n" + duplicate
                + "\n\n### 子乙\n\n子乙修改后的正文。\n";
        var deleteReport = documentService.importDocument(new DomainDocumentService.DomainDocumentInput(
                "91-duplicate.md", "重复段落测试", "warehouse", deleted));
        assertThat(deleteReport.success()).isTrue();
        assertThat(deleteReport.version()).isEqualTo(4);
        assertDuplicateDocument(row.getId(), duplicate, 1);
        assertThat(chunkMapper.selectByDocumentId(row.getId())).noneMatch(chunk ->
                chunk.getContent().contains("子丙") || chunk.getContent().contains("子丁正文"));
        assertThat(embeddings.embeddedCount(duplicate)).isEqualTo(2);
        assertThat(indexService.reconcileDocument(row.getId()).clean()).isTrue();
        var repeat = documentService.importDocument(new DomainDocumentService.DomainDocumentInput(
                "91-duplicate.md", "重复段落测试", "warehouse", deleted));
        assertThat(repeat.success()).isTrue();
        assertThat(repeat.skipped()).isTrue();
        assertThat(embeddings.embeddedCount(duplicate)).isEqualTo(2);
        assertThat(indexService.reconcileDocument(row.getId()).clean()).isTrue();
    }

    private void assertDuplicateDocument(long documentId, String duplicate, int expectedDuplicateChunks) {
        List<AiDomainChunk> chunks = chunkMapper.selectByDocumentId(documentId);
        Map<Long, AiDomainChunk> byId = new java.util.HashMap<>();
        for (AiDomainChunk chunk : chunks) {
            byId.put(chunk.getId(), chunk);
        }
        long duplicateCount = chunks.stream()
                .filter(chunk -> chunk.getSearchable() != null && chunk.getSearchable() == 1)
                .filter(chunk -> chunk.getContent() != null && chunk.getContent().contains(duplicate))
                .count();
        assertThat(duplicateCount).isEqualTo(expectedDuplicateChunks);
        for (AiDomainChunk chunk : chunks) {
            if (chunk.getSearchable() != null && chunk.getSearchable() == 1) {
                if (chunk.getParentId() != null) {
                    AiDomainChunk parent = byId.get(chunk.getParentId());
                    assertThat(parent).as("子块父块存在").isNotNull();
                    assertThat(parent.getDocumentId()).isEqualTo(chunk.getDocumentId());
                    assertThat(parent.getSearchable()).isZero();
                }
            } else {
                assertThat(chunk.getParentId()).as("父块不得嵌套").isNull();
            }
        }
        long searchableCount = chunks.stream()
                .filter(chunk -> chunk.getSearchable() != null && chunk.getSearchable() == 1).count();
        long esCount = terms.searchByTerm(alias, "documentId", documentId, List.of("chunkId"), 100,
                com.qiheng.erp.search.SearchScope.unrestricted(), Map.class).hits().size();
        assertThat(esCount).isEqualTo(searchableCount);
    }

    private static String hostOf(String url) {
        String after = url.substring("jdbc:mysql://".length());
        int slash = after.indexOf('/');
        return slash < 0 ? after : after.substring(0, slash);
    }

    private void createTables() throws Exception {
        Path schema = locateRepoRoot().resolve("docs/plans/domain-rag-v1/schema.sql");
        Path temp = Files.createTempFile("domain-schema", ".sql");
        String text;
        try (var lines = Files.lines(schema, StandardCharsets.UTF_8)) {
            StringBuilder stripped = new StringBuilder();
            lines.forEach(line -> stripped.append(line.replaceAll("^\\s*--.*$", "")).append('\n'));
            text = stripped.toString();
        } finally {
            Files.deleteIfExists(temp);
        }
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            for (String sql : text.split(";")) {
                String trimmed = sql.strip();
                if (!trimmed.isEmpty()) {
                    statement.execute(trimmed);
                }
            }
        }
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

    private static final class DeterministicEmbeddingService implements EmbeddingService {
        private final String model;
        private final int dimensions;
        private final AtomicInteger calls = new AtomicInteger();
        private final Map<String, Integer> embeddedTextCounts = new java.util.concurrent.ConcurrentHashMap<>();

        private DeterministicEmbeddingService(String model, int dimensions) {
            this.model = model;
            this.dimensions = dimensions;
        }

        int embeddedCount(String text) {
            return embeddedTextCounts.getOrDefault(text, 0);
        }

        @Override
        public String model() {
            return model;
        }

        @Override
        public int dimensions() {
            return dimensions;
        }

        @Override
        public List<float[]> embed(List<String> texts) {
            calls.incrementAndGet();
            List<float[]> result = new ArrayList<>();
            for (String text : texts) {
                embeddedTextCounts.merge(text, 1, Integer::sum);
                float[] vector = new float[dimensions];
                int seed = text.hashCode();
                for (int index = 0; index < dimensions; index++) {
                    seed = seed * 1103515245 + 12345;
                    vector[index] = ((seed >>> 8) % 1000 + 1) / 1000.0f;
                }
                result.add(vector);
            }
            return result;
        }
    }

}
