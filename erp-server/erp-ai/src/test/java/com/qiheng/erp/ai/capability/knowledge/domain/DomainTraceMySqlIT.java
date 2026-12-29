package com.qiheng.erp.ai.capability.knowledge.domain;




import com.qiheng.erp.ai.agent.knowledge.tool.SearchDomainKnowledgeTool;
import com.qiheng.erp.ai.agent.knowledge.context.DomainInjectionTrace;
import com.qiheng.erp.ai.agent.knowledge.context.DomainKnowledgeRuntime;
import com.alibaba.cloud.ai.graph.agent.tools.ToolContextConstants;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.qiheng.erp.ai.infrastructure.config.properties.AiDomainKnowledgeProperties;
import com.qiheng.erp.ai.infrastructure.persistence.mapper.AiAgentTraceMapper;
import com.qiheng.erp.ai.infrastructure.trace.AiAgentTraceRecorder;
import com.qiheng.erp.ai.shared.context.AgentToolContext;
import org.apache.ibatis.session.SqlSessionFactory;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.mybatis.spring.SqlSessionFactoryBean;
import org.mybatis.spring.SqlSessionTemplate;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.jdbc.datasource.DriverManagerDataSource;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 真实隔离 MySQL 验证工具 DOMAIN_RETRIEVAL / DOMAIN_INJECTION 流水写入 JSON。 */
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
@EnabledIfEnvironmentVariable(named = "ERP_DOMAIN_REAL_IT", matches = "true")
class DomainTraceMySqlIT {

    private final ObjectMapper mapper = new ObjectMapper();
    private String database;
    private String serverUrl;
    private String dbUser;
    private String dbPassword;
    private String query;
    private DriverManagerDataSource dataSource;
    private AiAgentTraceMapper traceMapper;

    @BeforeAll
    void setUp() throws Exception {
        serverUrl = System.getenv("ERP_DOMAIN_IT_URL");
        dbUser = System.getenv("ERP_DOMAIN_IT_USERNAME");
        dbPassword = System.getenv("ERP_DOMAIN_IT_PASSWORD");
        assertThat(serverUrl).isNotBlank();
        assertThat(dbUser).isNotBlank();
        assertThat(dbPassword).isNotBlank();
        String withoutDb = serverUrl.replaceFirst("/[^/?]+(\\?|$)", "/$1");
        query = serverUrl.contains("?") ? serverUrl.substring(serverUrl.indexOf('?')) : "";
        String base = withoutDb.substring(0, withoutDb.indexOf('?')) + query;
        database = "erp_domain_trace_it_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (Connection connection = DriverManager.getConnection(base, dbUser, dbPassword);
             Statement statement = connection.createStatement()) {
            statement.execute("CREATE DATABASE `" + database + "` CHARACTER SET utf8mb4");
        }
        String host = serverUrl.substring("jdbc:mysql://".length());
        host = host.substring(0, host.indexOf('/'));
        dataSource = new DriverManagerDataSource("jdbc:mysql://" + host + "/" + database + query, dbUser,
                dbPassword);
        try (Connection connection = dataSource.getConnection(); Statement statement = connection.createStatement()) {
            statement.execute("""
                    CREATE TABLE ai_agent_trace (
                      id bigint NOT NULL AUTO_INCREMENT,
                      user_id bigint NOT NULL,
                      conversation_id bigint NOT NULL,
                      task_id varchar(192) NOT NULL,
                      agent_type varchar(32) NOT NULL,
                      event_type varchar(32) NOT NULL,
                      content json NOT NULL,
                      create_time datetime(6) NOT NULL DEFAULT CURRENT_TIMESTAMP(6),
                      PRIMARY KEY (id)
                    ) ENGINE=InnoDB DEFAULT CHARSET=utf8mb4
                    """);
        }
        var factoryBean = new SqlSessionFactoryBean();
        factoryBean.setDataSource(dataSource);
        var configuration = new org.apache.ibatis.session.Configuration();
        configuration.setMapUnderscoreToCamelCase(true);
        configuration.addMapper(AiAgentTraceMapper.class);
        factoryBean.setConfiguration(configuration);
        SqlSessionFactory factory = factoryBean.getObject();
        traceMapper = new SqlSessionTemplate(factory).getMapper(AiAgentTraceMapper.class);
    }

    @AfterAll
    void tearDown() throws Exception {
        if (database == null) {
            return;
        }
        String host = serverUrl.substring("jdbc:mysql://".length());
        host = host.substring(0, host.indexOf('/'));
        try (Connection connection = DriverManager.getConnection("jdbc:mysql://" + host + "/" + query,
                dbUser, dbPassword); Statement statement = connection.createStatement()) {
            statement.execute("DROP DATABASE IF EXISTS `" + database + "`");
        } catch (Exception ignored) {
            // 隔离测试库清理失败不覆盖测试结果。
        }
    }

    @Test
    void searchAndInjectionTracesPersistInRealMySql() throws Exception {
        AiDomainKnowledgeProperties properties = new AiDomainKnowledgeProperties(true, "ai_domain_knowledge",
                new AiDomainKnowledgeProperties.Embedding("qwen3-embedding:0.6b", 1024, 8,
                        "http://127.0.0.1:11434", 5000), null, null, null, null,
                new AiDomainKnowledgeProperties.Llm("qwen3.5:2b-erp-10k", 10240, false, 0,
                        "http://127.0.0.1:11434", 5000, 1024), null, null, null, null);
        DomainKnowledgeService service = mock(DomainKnowledgeService.class);
        DomainKnowledgeBlock block = new DomainKnowledgeBlock(301, 10, 2, null, "库存积压",
                "文档 > 库存积压", "库存积压原因正文", "h301", 30, 1, true);
        var trace = new DomainTurnTrace("tool", DomainQueryDecision.retrieve("改写", false, null, "m", 1),
                new DomainRetrievalTrace("tool", "为什么积压", "改写", true, false, null, 0, 0, List.of(),
                        List.of(), List.of(), 0.6, List.of(), List.of(301L), List.of(), "m", false, false,
                        false, List.of(), 1, 2, 3), List.of(301L), List.of(), List.of(), Map.of(), List.of(),
                0, 0, List.of(), 5);
        when(service.searchForToolByRefs(anyString(), any())).thenReturn(new DomainToolOutcome(
                List.of(block), trace, List.of(), null, null, false));
        var runtime = new DomainKnowledgeRuntime(DomainKnowledgeRuntime.AGENT_MAIN, Map.of(), 17000, 2000,
                List.of(), true, Set.of(), Set.of(), Set.of());
        var tool = new SearchDomainKnowledgeTool(service, properties, mapper, traceMapper);
        Map<String, Object> toolContext = new HashMap<>();
        toolContext.put(AgentToolContext.CONTEXT_KEY, new AgentToolContext(7L, 9L, "2026-12-29"));
        toolContext.put(AgentToolContext.CURRENT_RUN_ID, "run-mysql-1");
        toolContext.put(DomainKnowledgeRuntime.METADATA_KEY, runtime);
        toolContext.put(ToolContextConstants.AGENT_STATE_FOR_UPDATE_CONTEXT_KEY, new LinkedHashMap<String, Object>());
        String payload = tool.search("为什么积压", new ToolContext(toolContext));
        assertThat(payload).contains("库存积压原因正文");
        new AiAgentTraceRecorder(traceMapper, mapper,
                new AiAgentTraceRecorder.Scope(7L, 9L, "run-mysql-1", "MAIN"))
                .record("DOMAIN_INJECTION", DomainInjectionTrace.from("run-mysql-1", runtime));
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(
                     "SELECT event_type, content FROM ai_agent_trace WHERE user_id = 7 AND conversation_id = 9 "
                             + "AND task_id = 'run-mysql-1' ORDER BY id")) {
            statement.executeQuery();
            Map<String, String> contents = new LinkedHashMap<>();
            try (ResultSet resultSet = statement.executeQuery()) {
                while (resultSet.next()) {
                    contents.put(resultSet.getString(1), resultSet.getString(2));
                }
            }
            assertThat(contents).containsKeys("DOMAIN_RETRIEVAL", "DOMAIN_INJECTION");
            assertThat(mapper.readTree(contents.get("DOMAIN_RETRIEVAL")).path("trigger").asText()).isEqualTo("tool");
            assertThat(mapper.readTree(contents.get("DOMAIN_RETRIEVAL")).path("addedIds").toString())
                    .contains("301");
            assertThat(mapper.readTree(contents.get("DOMAIN_INJECTION")).path("mapIds").toString())
                    .doesNotContain("301");
        }
    }
}
