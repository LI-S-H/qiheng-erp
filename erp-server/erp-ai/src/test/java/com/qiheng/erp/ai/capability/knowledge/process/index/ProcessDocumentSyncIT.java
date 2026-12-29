package com.qiheng.erp.ai.capability.knowledge.process.index;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.process.ProcessDocumentService;
import com.qiheng.erp.ai.capability.knowledge.process.model.ProcessDocumentInput;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.entity.AiProcessKnowledge;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiProcessKnowledgeMapper;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchIndexService;
import com.qiheng.erp.search.config.SearchConfiguration;
import com.qiheng.erp.search.config.SearchProperties;
import com.qiheng.erp.search.domain.EmbeddingService;
import com.qiheng.erp.search.domain.OllamaEmbeddingModel;
import com.qiheng.erp.search.domain.SearchTermQueryService;
import com.qiheng.erp.search.domain.SpringAiEmbeddingService;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.mybatis.spring.transaction.SpringManagedTransactionFactory;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P4 真实 MySQL + 真实 ES + 真实 Ollama embedding 的隔离集成测试。
 * 需要 ERP_PROCESS_REAL_IT=true、ERP_PROCESS_IT_URL/USERNAME/PASSWORD、ERP_SEARCH_ES_PASSWORD。
 * 测试创建随机隔离库/随机索引，结束后清理，不触碰开发主库或主索引。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "ERP_PROCESS_REAL_IT", matches = "true")
class ProcessDocumentSyncIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> FIELDS = List.of("id", "knowledgeType", "name", "aliases", "description",
            "embedding", "version", "status");

    private String database;
    private String serverUrl;
    private String dbUser;
    private String dbPassword;
    private String alias;
    private DriverManagerDataSource dataSource;
    private AiProcessKnowledgeMapper mapper;
    private Rest5Client restClient;
    private Rest5ClientTransport transport;
    private SearchIndexService indices;
    private SearchDocumentService documents;
    private ProcessIndexService indexService;
    private ProcessDocumentService documentService;

    @BeforeAll
    void setUp() throws Exception {
        serverUrl = System.getenv("ERP_PROCESS_IT_URL");
        dbUser = System.getenv("ERP_PROCESS_IT_USERNAME");
        dbPassword = System.getenv("ERP_PROCESS_IT_PASSWORD");
        String esPassword = System.getenv("ERP_SEARCH_ES_PASSWORD");
        assertThat(serverUrl).isNotBlank();
        assertThat(dbUser).isNotBlank();
        assertThat(dbPassword).isNotBlank();
        assertThat(esPassword).isNotBlank();
        String withoutDb = serverUrl.replaceFirst("/[^/?]+(\\?|$)", "/$1");
        String query = serverUrl.contains("?") ? serverUrl.substring(serverUrl.indexOf('?')) : "";
        String base = withoutDb.substring(0, withoutDb.indexOf('?')) + query;
        database = "erp_process_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection connection = DriverManager.getConnection(base, dbUser, dbPassword);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE `" + database + "` CHARACTER SET utf8mb4");
        }
        String dbUrl = "jdbc:mysql://" + hostOf(serverUrl) + "/" + database + query;
        dataSource = new DriverManagerDataSource(dbUrl, dbUser, dbPassword);
        createTable();
        var factoryBean = new SqlSessionFactoryBean();
        factoryBean.setDataSource(dataSource);
        factoryBean.setTransactionFactory(new SpringManagedTransactionFactory());
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AiProcessKnowledgeMapper.class);
        factoryBean.setConfiguration(configuration);
        SqlSessionFactory factory = factoryBean.getObject();
        mapper = new SqlSessionTemplate(factory).getMapper(AiProcessKnowledgeMapper.class);

        alias = "ai_process_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        var properties = new AiProcessKnowledgeProperties(true, alias,
                new AiProcessKnowledgeProperties.Embedding("qwen3-embedding:0.6b", 1024, 8,
                        "http://127.0.0.1:11434", 30000),
                null, null, null, null, null, new AiProcessKnowledgeProperties.Sync(300));
        var searchProperties = new SearchProperties("http://127.0.0.1:9200", "elastic", esPassword, 3000, 5000,
                10, 50, 20, List.of(alias), Map.of(alias, FIELDS));
        var searchConfiguration = new SearchConfiguration();
        restClient = searchConfiguration.searchRest5Client(searchProperties);
        transport = searchConfiguration.searchTransport(restClient);
        ElasticsearchClient client = searchConfiguration.elasticsearchClient(transport);
        indices = searchConfiguration.searchIndexService(client, restClient, MAPPER);
        documents = searchConfiguration.searchDocumentService(client);
        SearchTermQueryService terms = new SearchTermQueryService(client, searchProperties);
        EmbeddingService embeddings = new SpringAiEmbeddingService(
                new OllamaEmbeddingModel("http://127.0.0.1:11434", "qwen3-embedding:0.6b", 1024, 30000, MAPPER),
                "qwen3-embedding:0.6b", 1024, 8);
        indexService = new ProcessIndexService(properties, mapper, indices, documents, terms, embeddings, MAPPER);
        documentService = new ProcessDocumentService(properties, mapper, indexService);
    }

    @AfterAll
    void tearDown() throws Exception {
        try {
            if (indices != null) {
                for (String physical : indices.aliasIndices(alias)) {
                    indices.deleteIndex(physical);
                }
                for (String physical : indices.aliasIndices(alias + "_previous")) {
                    indices.deleteIndex(physical);
                }
                for (String name : indices.indexMetadata(alias + "_v").fieldNames().hasNext()
                        ? listNames(indices.indexMetadata(alias + "_v")) : List.<String>of()) {
                    if (name.startsWith(alias + "_v")) {
                        indices.deleteIndex(name);
                    }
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
                        "jdbc:mysql://" + hostOf(serverUrl) + "/?" + dbQuery(), dbUser, dbPassword);
                     Statement statement = connection.createStatement()) {
                    statement.execute("DROP DATABASE IF EXISTS `" + database + "`");
                } catch (Exception ignored) {
                    // 隔离库清理失败不覆盖测试结果
                }
            }
        }
    }

    private List<String> listNames(com.fasterxml.jackson.databind.JsonNode root) {
        List<String> names = new java.util.ArrayList<>();
        root.fieldNames().forEachRemaining(names::add);
        return names;
    }

    private String dbQuery() {
        return serverUrl.contains("?") ? serverUrl.substring(serverUrl.indexOf('?')) : "";
    }

    private void createTable() throws Exception {
        String sql = Files.readString(Path.of("..", "..", "docs", "database", "sql", "044_ai_process_knowledge.sql"),
                StandardCharsets.UTF_8);
        StringBuilder ddl = new StringBuilder();
        for (String line : sql.split("\\R")) {
            if (!line.trim().startsWith("--")) {
                ddl.append(line).append('\n');
            }
        }
        try (Connection connection = DriverManager.getConnection(dataSource.getUrl(), dbUser, dbPassword);
             Statement statement = connection.createStatement()) {
            statement.execute(ddl.toString().trim());
        }
    }

    private ProcessDocumentInput doc(String type, String op, String name, String description, String content) {
        return new ProcessDocumentInput(type, "PURCHASE_ORDER", op, name, List.of(name + "别名"), description,
                content);
    }

    @Test
    void fullLifecycleSyncVersionGuardRetryRebuildAndReconcile() throws Exception {
        assertThat(documentService.initializeIndex().success()).isTrue();
        assertThat(indices.aliasIndices(alias)).containsExactly(alias + "_v1");

        String processContent = "# 采购订单流程\n\n```mermaid\nstateDiagram-v2\n  [*] --> DRAFT\n```\n";
        var process = documentService.importDocument(doc("PROCESS", "", "采购订单流程",
                "采购订单从草稿到入库完成或取消的完整业务流程与状态流转。", processContent));
        assertThat(process.success()).as(process.error()).isTrue();
        assertThat(process.version()).isEqualTo(1);
        Map<String, Object> processEs = documents.getDocumentWithVectors(alias, String.valueOf(process.id()), Map.class);
        assertThat(processEs).containsEntry("knowledgeType", "PROCESS")
                .containsEntry("version", 1).containsEntry("status", 1)
                .doesNotContainKey("content");
        assertThat((List<?>) processEs.get("embedding")).hasSize(1024);
        assertThat(mapper.selectAnyById(process.id()).getSyncStatus()).isEqualTo("SUCCESS");

        var cancel = documentService.importDocument(doc("OPERATION", "CANCEL", "取消采购订单",
                "取消采购订单用于终止尚未完成且满足取消条件的采购业务，受入库事实限制。",
                "# 取消采购订单\n\n允许状态与影响说明。"));
        assertThat(cancel.success()).as(cancel.error()).isTrue();
        // 内容不变幂等跳过
        var skipped = documentService.importDocument(doc("OPERATION", "CANCEL", "取消采购订单",
                "取消采购订单用于终止尚未完成且满足取消条件的采购业务，受入库事实限制。",
                "# 取消采购订单\n\n允许状态与影响说明。"));
        assertThat(skipped.skipped()).isTrue();

        // 修改描述与正文：版本递增、重新生成向量
        Object oldEmbedding = documents.getDocumentWithVectors(alias, String.valueOf(cancel.id()), Map.class).get("embedding");
        var updated = documentService.importDocument(doc("OPERATION", "CANCEL", "取消采购订单",
                "取消采购订单用于终止尚未完成且满足取消条件的采购业务，已发生入库事实时不可取消，并需处理关联待确认入库单。",
                "# 取消采购订单\n\n更新后的允许状态与影响说明。"));
        assertThat(updated.success()).as(updated.error()).isTrue();
        assertThat(updated.version()).isEqualTo(2);
        Map<String, Object> cancelEs = documents.getDocumentWithVectors(alias, String.valueOf(cancel.id()), Map.class);
        assertThat(cancelEs).containsEntry("version", 2);
        assertThat(cancelEs.get("embedding")).isNotEqualTo(oldEmbedding);

        // 旧版本任务不得覆盖新版本投影
        var stale = indexService.syncDocument(cancel.id(), 1);
        assertThat(stale.success()).isFalse();
        assertThat(stale.error()).contains("版本已变化");
        assertThat(documents.getDocumentWithVectors(alias, String.valueOf(cancel.id()), Map.class)).containsEntry("version", 2);

        // 停用、启用、删除：投影与版本同步变化
        var disabled = documentService.setEnabled(cancel.id(), false);
        assertThat(disabled.success()).as(disabled.error()).isTrue();
        assertThat(disabled.version()).isEqualTo(3);
        assertThat(documents.getDocumentWithVectors(alias, String.valueOf(cancel.id()), Map.class)).isNull();
        var enabled = documentService.setEnabled(cancel.id(), true);
        assertThat(enabled.success()).as(enabled.error()).isTrue();
        assertThat(enabled.version()).isEqualTo(4);
        assertThat(documents.getDocumentWithVectors(alias, String.valueOf(cancel.id()), Map.class))
                .containsEntry("version", 4);
        var deleted = documentService.deleteDocument(cancel.id());
        assertThat(deleted.success()).isTrue();
        assertThat(deleted.version()).isEqualTo(5);
        assertThat(documents.getDocumentWithVectors(alias, String.valueOf(cancel.id()), Map.class)).isNull();
        // 重新启用以便全量重建覆盖两份启用文档
        assertThat(documentService.setEnabled(cancel.id(), true).success()).isTrue();

        // 失败重试与超时 PENDING 重试
        int processVersion = mapper.selectAnyById(process.id()).getVersion();
        mapper.updateSyncStatus(process.id(), processVersion, "FAILED", "simulated");
        var retryReports = documentService.retryFailed(10);
        assertThat(retryReports).anyMatch(item -> item.id() != null && item.id() == process.id() && item.success());
        assertThat(mapper.selectAnyById(process.id()).getSyncStatus()).isEqualTo("SUCCESS");
        try (Connection connection = DriverManager.getConnection(dataSource.getUrl(), dbUser, dbPassword);
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE ai_process_knowledge SET sync_status='PENDING', "
                             + "update_time=DATE_SUB(NOW(3), INTERVAL 10 MINUTE) WHERE id=?")) {
            statement.setLong(1, process.id());
            statement.executeUpdate();
        }
        var staleReports = documentService.retryFailed(10);
        assertThat(staleReports).anyMatch(item -> item.id() != null && item.id() == process.id() && item.success());
        assertThat(mapper.selectAnyById(process.id()).getSyncStatus()).isEqualTo("SUCCESS");

        // 只读对账：当前全部干净
        List<ProcessReconcileReport> clean = documentService.reconcileReadOnly();
        assertThat(clean).allMatch(ProcessReconcileReport::clean);
        // 注入孤儿投影，对账只报告不修改
        Map<String, Object> orphan = new java.util.LinkedHashMap<>(documents.getDocumentWithVectors(alias,
                String.valueOf(process.id()), Map.class));
        orphan.put("id", 999999L);
        documents.indexDocument(alias, "999999", orphan);
        documents.refresh(alias);
        List<ProcessReconcileReport> withOrphan = documentService.reconcileReadOnly();
        assertThat(withOrphan).anyMatch(item -> !item.clean() && item.extra().contains("999999"));
        documents.deleteDocument(alias, "999999");
        documents.refresh(alias);

        // 重建到新物理索引并切换别名，保留 previous 回滚别名
        var rebuilt = documentService.rebuildIndex();
        assertThat(rebuilt.success()).as(rebuilt.error()).isTrue();
        assertThat(rebuilt.indexed()).isEqualTo(2);
        String newPhysical = indices.aliasIndices(alias).getFirst();
        assertThat(newPhysical).isNotEqualTo(alias + "_v1");
        assertThat(indices.aliasIndices(alias + "_previous")).containsExactly(alias + "_v1");
        assertThat(indices.count(alias)).isEqualTo(2);
        assertThat(documentService.reconcileReadOnly()).allMatch(ProcessReconcileReport::clean);

        // 过期冗余索引清理：未被别名绑定的受管临时索引可清理，当前/回滚索引保留
        String temp = alias + "_v999999999999";
        indices.createIndex(temp, ProcessIndexSchema.definition(1024, "qwen3-embedding:0.6b"));
        Thread.sleep(10);
        List<String> cleaned = documentService.cleanupStaleIndices(1);
        assertThat(cleaned).contains(temp);
        assertThat(indices.aliasExists(alias)).isTrue();
        assertThat(indices.indexExists(newPhysical)).isTrue();
    }

    private static String hostOf(String jdbcUrl) {
        String rest = jdbcUrl.substring("jdbc:mysql://".length());
        int slash = rest.indexOf('/');
        return slash < 0 ? rest : rest.substring(0, slash);
    }
}
