package com.qiheng.erp.ai.capability.knowledge.process;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.knowledge.process.index.ProcessIndexService;
import com.qiheng.erp.ai.infrastructure.config.properties.AiProcessKnowledgeProperties;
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
import java.sql.Statement;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P9 种子导入验证：读取 docs/knowledge/process 全部文档，在隔离随机 MySQL 库 + 随机 ES 索引 +
 * 真实 Ollama embedding 中导入并核对文档数量和对账结果；不触碰开发主库或主索引。
 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "ERP_PROCESS_REAL_IT", matches = "true")
class ProcessKnowledgeSeedIT {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final List<String> FIELDS = List.of("id", "knowledgeType", "name", "aliases", "description",
            "embedding", "version", "status");

    private String database;
    private String serverUrl;
    private String dbUser;
    private String dbPassword;
    private String alias;
    private Rest5Client restClient;
    private Rest5ClientTransport transport;
    private SearchIndexService indices;
    private SearchDocumentService documents;
    private AiProcessKnowledgeMapper mapper;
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
        database = "erp_process_seed_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection connection = DriverManager.getConnection(base, dbUser, dbPassword);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE `" + database + "` CHARACTER SET utf8mb4");
        }
        String dbUrl = "jdbc:mysql://" + hostOf(serverUrl) + "/" + database + query;
        var dataSource = new DriverManagerDataSource(dbUrl, dbUser, dbPassword);
        String sql = Files.readString(Path.of("..", "..", "docs", "database", "sql", "044_ai_process_knowledge.sql"),
                StandardCharsets.UTF_8);
        StringBuilder ddl = new StringBuilder();
        for (String line : sql.split("\\R")) {
            if (!line.trim().startsWith("--")) {
                ddl.append(line).append('\n');
            }
        }
        try (Connection connection = DriverManager.getConnection(dbUrl, dbUser, dbPassword);
             Statement statement = connection.createStatement()) {
            statement.execute(ddl.toString().trim());
        }
        var factoryBean = new SqlSessionFactoryBean();
        factoryBean.setDataSource(dataSource);
        factoryBean.setTransactionFactory(new SpringManagedTransactionFactory());
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AiProcessKnowledgeMapper.class);
        factoryBean.setConfiguration(configuration);
        SqlSessionFactory factory = factoryBean.getObject();
        mapper = new SqlSessionTemplate(factory).getMapper(AiProcessKnowledgeMapper.class);

        alias = "ai_process_seed_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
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
        var indexService = new ProcessIndexService(properties, mapper, indices, documents, terms, embeddings, MAPPER);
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
                        "jdbc:mysql://" + hostOf(serverUrl) + "/?", dbUser, dbPassword);
                     Statement statement = connection.createStatement()) {
                    statement.execute("DROP DATABASE IF EXISTS `" + database + "`");
                } catch (Exception ignored) {
                    // 隔离库清理失败不覆盖测试结果
                }
            }
        }
    }

    private String hostOf(String url) {
        String rest = url.substring("jdbc:mysql://".length());
        int slash = rest.indexOf('/');
        return slash < 0 ? rest : rest.substring(0, slash);
    }

    @Test
    void seedAllProcessKnowledgeDocumentsIntoIsolatedMysqlAndIndex() throws Exception {
        assertThat(documentService.initializeIndex().success()).isTrue();
        List<ProcessKnowledgeDocLoader.Document> docs = ProcessKnowledgeDocLoader.load(
                Path.of("..", "..", "docs", "knowledge", "process"));
        assertThat(docs).hasSizeGreaterThanOrEqualTo(40);
        for (var doc : docs) {
            var result = documentService.importDocument(doc.toInput());
            assertThat(result.success()).as(doc.file() + ": " + result.error()).isTrue();
        }
        assertThat(mapper.selectAll()).hasSize(docs.size());
        assertThat(mapper.selectAll()).allMatch(row -> "SUCCESS".equals(row.getSyncStatus()));
        var reports = documentService.reconcileReadOnly();
        for (var report : reports) {
            assertThat(report.clean()).as("reconcile issues " + report.issues()).isTrue();
        }
        // 幂等重复导入不增加版本
        var again = documentService.importDocument(docs.getFirst().toInput());
        assertThat(again.success()).isTrue();
        assertThat(again.skipped()).isTrue();
        assertThat(mapper.selectAll()).hasSize(docs.size());
    }
}
