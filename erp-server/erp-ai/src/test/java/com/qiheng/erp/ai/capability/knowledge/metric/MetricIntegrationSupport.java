package com.qiheng.erp.ai.capability.knowledge.metric;

import co.elastic.clients.elasticsearch.ElasticsearchClient;
import co.elastic.clients.transport.rest5_client.Rest5ClientTransport;
import co.elastic.clients.transport.rest5_client.low_level.Rest5Client;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.capability.sql.DataScope;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiMetricMapper;
import com.qiheng.erp.ai.shared.schema.AuthorizedSchemaSnapshot;
import com.qiheng.erp.search.SearchDocumentService;
import com.qiheng.erp.search.SearchIndexService;
import com.qiheng.erp.search.SearchService;
import com.qiheng.erp.search.config.SearchConfiguration;
import com.qiheng.erp.search.config.SearchProperties;
import org.apache.ibatis.session.SqlSessionFactory;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** 指标真实集成测试夹具：独立测试别名、直连 MySQL 与官方 ES 客户端。 */
final class MetricIntegrationSupport implements AutoCloseable {

    final ObjectMapper objectMapper = new ObjectMapper();
    final SearchProperties searchProperties;
    final Rest5Client restClient;
    final Rest5ClientTransport transport;
    final ElasticsearchClient client;
    final SearchIndexService indices;
    final SearchDocumentService documents;
    final SearchService search;
    final AiMetricMapper mapper;
    final DriverManagerDataSource dataSource;
    final String alias;

    MetricIntegrationSupport(String alias, String esUrl) throws Exception {
        this.alias = alias;
        String esPassword = System.getenv("ERP_SEARCH_ES_PASSWORD");
        String dbUrl = System.getenv("ERP_METRIC_IT_URL");
        String dbUser = System.getenv("ERP_METRIC_IT_USER");
        String dbPassword = System.getenv("ERP_METRIC_IT_PASSWORD");
        if (esPassword == null || esPassword.isBlank() || dbUrl == null || dbUser == null || dbPassword == null) {
            throw new IllegalStateException("缺少 ERP_SEARCH_ES_PASSWORD/ERP_METRIC_IT_* 环境变量");
        }
        this.searchProperties = new SearchProperties(esUrl, "elastic", esPassword, 3000, 5000, 10, 50, 20,
                List.of(alias), Map.of(alias, List.of("id", "name", "name.keyword", "aliases", "aliases.keyword",
                "keywords", "description", "moduleCode", "status", "version")));
        var configuration = new SearchConfiguration();
        this.restClient = configuration.searchRest5Client(searchProperties);
        this.transport = configuration.searchTransport(restClient);
        this.client = configuration.elasticsearchClient(transport);
        this.indices = configuration.searchIndexService(client, restClient, objectMapper);
        this.documents = configuration.searchDocumentService(client);
        this.search = configuration.searchService(client, searchProperties);
        this.dataSource = new DriverManagerDataSource(dbUrl, dbUser, dbPassword);
        this.mapper = createMapper(dataSource);
    }

    private AiMetricMapper createMapper(DriverManagerDataSource source) throws Exception {
        var factoryBean = new SqlSessionFactoryBean();
        factoryBean.setDataSource(source);
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AiMetricMapper.class);
        factoryBean.setConfiguration(configuration);
        SqlSessionFactory factory = factoryBean.getObject();
        return new SqlSessionTemplate(factory).getMapper(AiMetricMapper.class);
    }

    void insertMetric(long id, String name, String aliasesJson, String keywordsJson, String description,
                      String formula, String dependenciesJson, String requirementsJson, String unit,
                      String moduleCode, int status, int version, int deleted) throws SQLException {
        String sql = "INSERT INTO ai_metric (id, name, aliases, keywords, description, formula, dependencies, "
                + "requirements, unit, module_code, status, version, deleted) "
                + "VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setLong(1, id);
            statement.setString(2, name);
            statement.setString(3, aliasesJson);
            statement.setString(4, keywordsJson);
            statement.setString(5, description);
            statement.setString(6, formula);
            statement.setString(7, dependenciesJson);
            statement.setString(8, requirementsJson);
            statement.setString(9, unit);
            statement.setString(10, moduleCode);
            statement.setInt(11, status);
            statement.setInt(12, version);
            statement.setInt(13, deleted);
            statement.executeUpdate();
        }
    }

    void updateMetric(long id, String name, String description, int status, int version, int deleted)
            throws SQLException {
        String sql = "UPDATE ai_metric SET name = ?, description = ?, status = ?, version = ?, deleted = ? WHERE id = ?";
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, name);
            statement.setString(2, description);
            statement.setInt(3, status);
            statement.setInt(4, version);
            statement.setInt(5, deleted);
            statement.setLong(6, id);
            statement.executeUpdate();
        }
    }

    void updateVersionAndName(long id, String name, int version) throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "UPDATE ai_metric SET name = ?, version = ? WHERE id = ?")) {
            statement.setString(1, name);
            statement.setInt(2, version);
            statement.setLong(3, id);
            statement.executeUpdate();
        }
    }

    /** 按权限读取登记 Schema 元数据，供真实 IT 装配 SchemaProvider；只读。 */
    AuthorizedSchemaSnapshot schemaSnapshot(List<String> permissions) throws SQLException {
        DataScope scope = DataScope.of(permissions);
        List<AuthorizedSchemaSnapshot.Table> tables = new ArrayList<>();
        Map<String, List<AuthorizedSchemaSnapshot.Column>> columns = new LinkedHashMap<>();
        try (Connection connection = dataSource.getConnection()) {
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT table_name, business_name, module_code FROM ai_data_table WHERE deleted=0 AND status=1 ORDER BY sort_order");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    String module = rs.getString(3);
                    if (!scope.admin() && !scope.modules().contains(module)) {
                        continue;
                    }
                    String table = rs.getString(1);
                    tables.add(new AuthorizedSchemaSnapshot.Table(table, rs.getString(2), module, false, "id"));
                    columns.put(table, new ArrayList<>());
                }
            }
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT table_name, column_name FROM ai_data_table_column WHERE deleted=0 AND status=1");
                 ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    List<AuthorizedSchemaSnapshot.Column> list = columns.get(rs.getString(1));
                    if (list != null) {
                        list.add(new AuthorizedSchemaSnapshot.Column(rs.getString(2), true, false));
                    }
                }
            }
        }
        return AuthorizedSchemaSnapshot.of("", tables, columns);
    }

    void deleteTestRows() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("DELETE FROM ai_metric WHERE id >= 9000")) {
            statement.executeUpdate();
        }
    }

    long countNotDeleted() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT COUNT(*) FROM ai_metric WHERE deleted = 0");
             var result = statement.executeQuery()) {
            result.next();
            return result.getLong(1);
        }
    }

    void cleanupAlias() {
        try {
            for (String physical : indices.aliasIndices(alias)) {
                indices.deleteIndex(physical);
            }
        } catch (RuntimeException ignored) {
            // 清理失败不覆盖测试结果，现场保留便于排查。
        }
    }

    @Override
    public void close() throws Exception {
        cleanupAlias();
        try {
            transport.close();
        } catch (Exception ignored) {
        }
        try {
            restClient.close();
        } catch (Exception ignored) {
        }
    }

}
